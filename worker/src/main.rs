mod protocol;

use flate2::read::GzDecoder;
use protocol::{
    AsrErrorCode, AsrServerMode, AsrState, AudioCodec, C2SPacket, PROTOCOL_VERSION, S2CPacket,
    TranscriptKind, decode_c2s, encode_s2c, read_frame, write_frame,
};
use std::env;
use std::fs::File;
use std::io::{BufReader, Read};
use std::net::{TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::thread;
use std::time::Instant;
use tinyasr::{Event, Files, Models, Options, Session, Word};

struct Config {
    bind: String,
    model_path: Option<PathBuf>,
    vad_path: Option<PathBuf>,
    threads: usize,
    beam: usize,
    default_lang: String,
    verbose: bool,
}

fn parse_args() -> Config {
    let default_threads = thread::available_parallelism()
        .map(|n| n.get().clamp(1, 4))
        .unwrap_or(2);
    let mut cfg = Config {
        bind: "127.0.0.1:25599".to_string(),
        model_path: None,
        vad_path: None,
        threads: default_threads,
        beam: tinyasr::DEFAULT_BEAM,
        default_lang: "ru".to_string(),
        verbose: false,
    };

    let mut args = env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--bind" => {
                if let Some(v) = args.next() {
                    cfg.bind = v;
                }
            }
            "--model" => {
                if let Some(v) = args.next() {
                    cfg.model_path = Some(PathBuf::from(v));
                }
            }
            "--vad" => {
                if let Some(v) = args.next() {
                    cfg.vad_path = Some(PathBuf::from(v));
                }
            }
            "--threads" => {
                if let Some(v) = args.next() {
                    if let Ok(n) = v.parse::<usize>() {
                        cfg.threads = n.clamp(1, 16);
                    }
                }
            }
            "--beam" => {
                if let Some(v) = args.next() {
                    if let Ok(n) = v.parse::<usize>() {
                        cfg.beam = n.clamp(1, 8);
                    }
                }
            }
            "--lang" | "--default-lang" => {
                if let Some(v) = args.next() {
                    cfg.default_lang = v;
                }
            }
            "--verbose" | "-v" => {
                cfg.verbose = true;
            }
            "--help" | "-h" => {
                println!(
                    "sqdasr-worker — TelegramMessenger/TinyASR streaming worker for sqdasr\n\
                     Options:\n  \
                     --bind <host:port>      Listen address (default: 127.0.0.1:25599)\n  \
                     --model <path>          Path to .tzf or .tzf.gz model (auto-detects models/en-ru-uk.tzf[.gz])\n  \
                     --vad <path>            Path to silero_vad.onnx[.gz] (auto-detects models/silero_vad.onnx[.gz])\n  \
                     --threads <n>           Inference threads (default: {default_threads})\n  \
                     --beam <n>              Full-context beam width (default: 4)\n  \
                     --lang <code>           Fallback language code (default: ru)\n  \
                     --verbose, -v           Log per-connection and per-session events to stdout"
                );
                std::process::exit(0);
            }
            other => {
                eprintln!("[sqdasr-worker] Unknown argument ignored: {other}");
            }
        }
    }
    cfg
}

fn find_model_file(explicit: Option<PathBuf>, candidates: &[&str]) -> Option<PathBuf> {
    if let Some(p) = explicit {
        return Some(p);
    }

    let mut search_roots = Vec::new();
    if let Ok(cwd) = env::current_dir() {
        search_roots.push(cwd.clone());
        if let Some(parent) = cwd.parent() {
            search_roots.push(parent.to_path_buf());
        }
    }
    if let Ok(exe) = env::current_exe() {
        // Walk up from worker/target/release/sqdasr-worker.exe -> worker -> sqdasr
        let mut cur = exe.parent();
        for _ in 0..4 {
            if let Some(dir) = cur {
                search_roots.push(dir.to_path_buf());
                cur = dir.parent();
            }
        }
    }

    for root in search_roots {
        for rel in candidates {
            let p = root.join(rel);
            if p.is_file() {
                return Some(p);
            }
        }
    }
    None
}

fn read_maybe_gzip(path: &Path) -> Result<Vec<u8>, String> {
    let file = File::open(path).map_err(|e| format!("cannot open {}: {e}", path.display()))?;
    let mut reader = BufReader::new(file);
    let is_gz = path
        .extension()
        .and_then(|e| e.to_str())
        .is_some_and(|e| e.eq_ignore_ascii_case("gz"));

    if is_gz {
        let mut decoder = GzDecoder::new(reader);
        let mut out = Vec::new();
        decoder
            .read_to_end(&mut out)
            .map_err(|e| format!("gzip decompress failed for {}: {e}", path.display()))?;
        Ok(out)
    } else {
        let mut out = Vec::new();
        reader
            .read_to_end(&mut out)
            .map_err(|e| format!("read failed for {}: {e}", path.display()))?;
        Ok(out)
    }
}

fn format_words(words: &[Word]) -> String {
    let mut out = String::new();
    for w in words {
        let t = w.text.trim();
        if t.is_empty() {
            continue;
        }
        if !out.is_empty() && !w.join {
            out.push(' ');
        }
        out.push_str(t);
    }
    out
}

fn pick_language(models: &Models, requested: &str, default_lang: &str) -> String {
    let available = models.langs();
    let norm = requested.trim();
    if !norm.is_empty() {
        if let Some(found) = available
            .iter()
            .find(|c| c.eq_ignore_ascii_case(norm) || c.starts_with(&format!("{norm}-")))
        {
            return (*found).to_string();
        }
    }
    if let Some(found) = available
        .iter()
        .find(|c| c.eq_ignore_ascii_case(default_lang))
    {
        return (*found).to_string();
    }
    available
        .first()
        .map(|s| (*s).to_string())
        .unwrap_or_else(|| "ru".to_string())
}

struct ActiveSession<'m> {
    session_id: i32,
    lang: String,
    session: Session<'m>,
    started_at: Instant,
    segment_counter: i32,
    last_interim: String,
    committed_any: bool,
    pcm_samples_total: usize,
}

fn handle_client(
    mut stream: TcpStream,
    models: Arc<Models>,
    beam: usize,
    default_lang: String,
    verbose: bool,
) {
    let peer = stream
        .peer_addr()
        .map(|a| a.to_string())
        .unwrap_or_else(|_| "unknown".to_string());
    let _ = stream.set_nodelay(true);
    if verbose {
        println!("[sqdasr-worker] Client connected: {peer}");
    }

    let mut active: Option<ActiveSession<'_>> = None;

    loop {
        let payload = match read_frame(&mut stream) {
            Ok(Some(bytes)) => bytes,
            Ok(None) => break,
            Err(e) => {
                eprintln!("[sqdasr-worker] Read error from {peer}: {e}");
                break;
            }
        };

        let packet = match decode_c2s(&payload) {
            Ok(p) => p,
            Err(e) => {
                eprintln!("[sqdasr-worker] Malformed packet from {peer}: {e}");
                let _ = send_packet(
                    &mut stream,
                    &S2CPacket::Error {
                        session_id: 0,
                        code: AsrErrorCode::BadAudio,
                        reason: e,
                    },
                );
                continue;
            }
        };

        match packet {
            C2SPacket::Hello {
                protocol_version,
                supported_codecs,
                client_version,
            } => {
                if protocol_version != PROTOCOL_VERSION {
                    let _ = send_packet(
                        &mut stream,
                        &S2CPacket::Error {
                            session_id: 0,
                            code: AsrErrorCode::UnsupportedProtocol,
                            reason: format!("Expected protocol v{PROTOCOL_VERSION}, got v{protocol_version}"),
                        },
                    );
                    continue;
                }
                let codec = if supported_codecs.contains(&AudioCodec::PcmS16Le16kMono) {
                    AudioCodec::PcmS16Le16kMono
                } else {
                    AudioCodec::Opus16kMono
                };
                if verbose {
                    println!(
                        "[sqdasr-worker] Handshake from client v{client_version} -> selected codec={codec:?}"
                    );
                }
                let langs: Vec<String> = models.langs().into_iter().map(str::to_string).collect();
                let resolved_default = pick_language(&models, "", &default_lang);
                let _ = send_packet(
                    &mut stream,
                    &S2CPacket::ServerConfig {
                        enabled: true,
                        max_phrase_duration_ms: 25_000,
                        cooldown_ms: 200,
                        mode: AsrServerMode::Streaming,
                        selected_codec: codec,
                        server_version: format!("tinyasr-v{}", tinyasr::version()),
                        default_language: resolved_default,
                        available_languages: langs,
                    },
                );
            }

            C2SPacket::SessionStart {
                session_id,
                codec,
                sample_rate_hz,
                channels,
                frame_duration_ms: _,
                language_hint,
                hotwords,
            } => {
                if codec != AudioCodec::PcmS16Le16kMono {
                    let _ = send_packet(
                        &mut stream,
                        &S2CPacket::Error {
                            session_id,
                            code: AsrErrorCode::UnsupportedCodec,
                            reason: "Worker expects PCM_S16LE_16K_MONO on localhost".into(),
                        },
                    );
                    continue;
                }
                if sample_rate_hz != tinyasr::SAMPLE_RATE as i32 || channels != 1 {
                    let _ = send_packet(
                        &mut stream,
                        &S2CPacket::Error {
                            session_id,
                            code: AsrErrorCode::BadAudio,
                            reason: format!("Expected 16000 Hz mono, got {sample_rate_hz} Hz {channels}ch"),
                        },
                    );
                    continue;
                }

                let lang = pick_language(&models, &language_hint, &default_lang);
                let t0 = Instant::now();
                let opt = Options {
                    clock: Some(Box::new(move || t0.elapsed().as_secs_f64())),
                    beam,
                    low_cpu: false,
                    ..Options::default()
                };

                match Session::new(&models, &lang, opt) {
                    Ok(mut session) => {
                        if !hotwords.is_empty() {
                            let refs: Vec<&str> = hotwords
                                .iter()
                                .map(String::as_str)
                                .filter(|s| !s.trim().is_empty())
                                .collect();
                            if !refs.is_empty() {
                                session.set_context_phrases(&refs, tinyasr::DEFAULT_CONTEXT_SCORE);
                            }
                        }
                        if verbose {
                            println!(
                                "[sqdasr-worker] Session #{session_id} started (lang={lang}, beam={beam}, hotwords={})",
                                hotwords.len()
                            );
                        }
                        active = Some(ActiveSession {
                            session_id,
                            lang,
                            session,
                            started_at: Instant::now(),
                            segment_counter: 0,
                            last_interim: String::new(),
                            committed_any: false,
                            pcm_samples_total: 0,
                        });
                        let _ = send_packet(
                            &mut stream,
                            &S2CPacket::StateUpdate {
                                session_id,
                                state: AsrState::Listening,
                            },
                        );
                    }
                    Err(e) => {
                        eprintln!("[sqdasr-worker] Failed to create TinyASR session: {e}");
                        let _ = send_packet(
                            &mut stream,
                            &S2CPacket::Error {
                                session_id,
                                code: AsrErrorCode::InternalError,
                                reason: e,
                            },
                        );
                    }
                }
            }

            C2SPacket::AudioChunk {
                session_id,
                sequence: _,
                frames,
                speech_active: _,
                rms_level: _,
            } => {
                let Some(sess) = active.as_mut() else {
                    continue;
                };
                if sess.session_id != session_id {
                    continue;
                }

                let total_samples: usize = frames.iter().map(|f| f.len() / 2).sum();
                if total_samples == 0 {
                    continue;
                }
                let mut pcm = Vec::with_capacity(total_samples);
                for frame in &frames {
                    for pair in frame.chunks_exact(2) {
                        let sample = i16::from_le_bytes([pair[0], pair[1]]);
                        pcm.push(sample as f32 / 32768.0);
                    }
                }
                sess.pcm_samples_total += pcm.len();

                let events = sess.session.push(&pcm);
                for ev in events {
                    match ev {
                        Event::Commit(words) => {
                            let text = format_words(&words);
                            if !text.is_empty() {
                                sess.segment_counter += 1;
                                sess.committed_any = true;
                                sess.last_interim.clear();
                                if verbose {
                                    println!("[sqdasr-worker] #{session_id} COMMIT: {text}");
                                }
                                let _ = send_packet(
                                    &mut stream,
                                    &S2CPacket::TranscriptUpdate {
                                        session_id,
                                        kind: TranscriptKind::Final,
                                        segment_id: sess.segment_counter,
                                        is_session_complete: false,
                                        text,
                                    },
                                );
                            }
                        }
                        Event::Partial { open, tail } => {
                            let mut combined = Vec::with_capacity(open.len() + tail.len());
                            combined.extend(open);
                            combined.extend(tail);
                            let text = format_words(&combined);
                            if text != sess.last_interim {
                                sess.last_interim = text.clone();
                                sess.segment_counter += 1;
                                let _ = send_packet(
                                    &mut stream,
                                    &S2CPacket::TranscriptUpdate {
                                        session_id,
                                        kind: TranscriptKind::Interim,
                                        segment_id: sess.segment_counter,
                                        is_session_complete: false,
                                        text,
                                    },
                                );
                            }
                        }
                        Event::Replace(_) | Event::Eou { .. } => {}
                    }
                }
            }

            C2SPacket::EndOfSpeech {
                session_id,
                last_sequence: _,
            } => {
                let Some(mut sess) = active.take() else {
                    continue;
                };
                if sess.session_id != session_id {
                    active = Some(sess);
                    continue;
                }

                let _ = send_packet(
                    &mut stream,
                    &S2CPacket::StateUpdate {
                        session_id,
                        state: AsrState::Processing,
                    },
                );

                let finish_start = Instant::now();
                let events = sess.session.finish();
                let mut final_parts = Vec::new();
                for ev in events {
                    match ev {
                        Event::Commit(words) | Event::Replace(words) => {
                            let t = format_words(&words);
                            if !t.is_empty() {
                                final_parts.push(t);
                            }
                        }
                        Event::Partial { .. } | Event::Eou { .. } => {}
                    }
                }

                let final_text = final_parts.join(" ");
                if verbose {
                    let audio_sec = sess.pcm_samples_total as f64 / tinyasr::SAMPLE_RATE as f64;
                    let finish_ms = finish_start.elapsed().as_millis();
                    println!(
                        "[sqdasr-worker] #{session_id} DONE (lang={}, audio={:.2}s, total={}ms, finish={}ms): \"{}\"",
                        sess.lang,
                        audio_sec,
                        sess.started_at.elapsed().as_millis(),
                        finish_ms,
                        final_text
                    );
                }

                sess.segment_counter += 1;
                let _ = send_packet(
                    &mut stream,
                    &S2CPacket::TranscriptUpdate {
                        session_id,
                        kind: TranscriptKind::Final,
                        segment_id: sess.segment_counter,
                        is_session_complete: true,
                        text: final_text,
                    },
                );
                let _ = send_packet(
                    &mut stream,
                    &S2CPacket::StateUpdate {
                        session_id,
                        state: AsrState::Idle,
                    },
                );
            }

            C2SPacket::SessionCancel { session_id, reason } => {
                if let Some(sess) = &active {
                    if sess.session_id == session_id {
                        if verbose {
                            println!("[sqdasr-worker] #{session_id} cancelled ({reason})");
                        }
                        active = None;
                    }
                }
            }
        }
    }

    if verbose {
        println!("[sqdasr-worker] Client disconnected: {peer}");
    }
}

fn send_packet(stream: &mut TcpStream, packet: &S2CPacket) -> std::io::Result<()> {
    let encoded = encode_s2c(packet);
    write_frame(stream, &encoded)
}

fn main() {
    let cfg = parse_args();

    let model_path = find_model_file(
        cfg.model_path,
        &[
            "models/en-ru-uk.tzf",
            "models/en-ru-uk.tzf.gz",
            "en-ru-uk.tzf",
            "en-ru-uk.tzf.gz",
        ],
    );
    let vad_path = find_model_file(
        cfg.vad_path,
        &[
            "models/silero_vad.onnx",
            "models/silero_vad.onnx.gz",
            "silero_vad.onnx",
            "silero_vad.onnx.gz",
        ],
    );

    let (Some(model_path), Some(vad_path)) = (model_path, vad_path) else {
        eprintln!("[sqdasr-worker] Model files not found!");
        eprintln!("Expected files in sqdasr/models/:");
        eprintln!("  - en-ru-uk.tzf.gz (or en-ru-uk.tzf)");
        eprintln!("  - silero_vad.onnx.gz (or silero_vad.onnx)");
        eprintln!();
        eprintln!("Download them with CMD (after disabling VPN):");
        eprintln!("  curl -L -o models\\en-ru-uk.tzf.gz https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/en-ru-uk.tzf.gz");
        eprintln!("  curl -L -o models\\silero_vad.onnx.gz https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/silero_vad.onnx.gz");
        std::process::exit(1);
    };

    println!("[sqdasr-worker] Loading ASR model: {}", model_path.display());
    println!("[sqdasr-worker] Loading Silero VAD: {}", vad_path.display());
    let load_start = Instant::now();

    let asr_bytes = read_maybe_gzip(&model_path).unwrap_or_else(|e| {
        eprintln!("[sqdasr-worker] Error loading ASR model: {e}");
        std::process::exit(1);
    });
    let vad_bytes = read_maybe_gzip(&vad_path).unwrap_or_else(|e| {
        eprintln!("[sqdasr-worker] Error loading VAD model: {e}");
        std::process::exit(1);
    });

    let mut models = Models::load(Files {
        asr: &asr_bytes,
        vad: &vad_bytes,
    })
    .unwrap_or_else(|e| {
        eprintln!("[sqdasr-worker] TinyASR model init failed: {e}");
        std::process::exit(1);
    });
    models.set_threads(cfg.threads);
    drop(asr_bytes);
    drop(vad_bytes);

    let langs = models.langs().join(", ");
    println!(
        "[sqdasr-worker] TinyASR ready in {} ms (langs=[{langs}], chunk={}ms, threads={}, beam={})",
        load_start.elapsed().as_millis(),
        models.chunk_ms(),
        cfg.threads,
        cfg.beam
    );

    let listener = TcpListener::bind(&cfg.bind).unwrap_or_else(|e| {
        eprintln!("[sqdasr-worker] Cannot bind {}: {e}", cfg.bind);
        std::process::exit(1);
    });
    println!("[sqdasr-worker] Listening on tcp://{}", cfg.bind);

    let shared_models = Arc::new(models);
    for incoming in listener.incoming() {
        match incoming {
            Ok(stream) => {
                let m = Arc::clone(&shared_models);
                let beam = cfg.beam;
                let lang = cfg.default_lang.clone();
                let verbose = cfg.verbose;
                thread::spawn(move || handle_client(stream, m, beam, lang, verbose));
            }
            Err(e) => {
                eprintln!("[sqdasr-worker] Accept error: {e}");
            }
        }
    }
}
