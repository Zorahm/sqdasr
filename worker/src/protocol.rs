use std::io::{self, Read, Write};

pub const WIRE_FORMAT_VERSION: u8 = 1;
pub const PROTOCOL_VERSION: u16 = 1;
pub const MAX_PLUGIN_MESSAGE_BYTES: usize = 32_767;
pub const MAX_OPUS_FRAMES_PER_CHUNK: usize = 8;
pub const MAX_OPUS_FRAME_BYTES: usize = 4_000;
pub const MAX_STRING_BYTES: usize = 4_096;
pub const MAX_LANGUAGES: usize = 32;
pub const MAX_HOTWORDS: usize = 64;

pub const PACKET_C2S_HELLO: u8 = 0x01;
pub const PACKET_C2S_SESSION_START: u8 = 0x02;
pub const PACKET_C2S_AUDIO_CHUNK: u8 = 0x03;
pub const PACKET_C2S_END_OF_SPEECH: u8 = 0x04;
pub const PACKET_C2S_SESSION_CANCEL: u8 = 0x05;

pub const PACKET_S2C_SERVER_CONFIG: u8 = 0x81;
pub const PACKET_S2C_STATE_UPDATE: u8 = 0x82;
pub const PACKET_S2C_TRANSCRIPT_UPDATE: u8 = 0x83;
pub const PACKET_S2C_ERROR: u8 = 0x84;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum AudioCodec {
    Opus16kMono = 1,
    PcmS16Le16kMono = 2,
}

impl AudioCodec {
    pub fn from_wire(id: u8) -> Option<Self> {
        match id {
            1 => Some(Self::Opus16kMono),
            2 => Some(Self::PcmS16Le16kMono),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum AsrServerMode {
    Disabled = 0,
    Streaming = 1,
    Utterance = 2,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum AsrState {
    Idle = 0,
    Listening = 1,
    Processing = 2,
    Error = 3,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum TranscriptKind {
    Interim = 0,
    Final = 1,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u16)]
#[allow(dead_code)]
pub enum AsrErrorCode {
    Unknown = 0,
    DisabledByServer = 1,
    NoPermission = 2,
    CooldownActive = 3,
    RateLimited = 4,
    MaxDurationExceeded = 5,
    UnsupportedProtocol = 6,
    UnsupportedCodec = 7,
    BadAudio = 8,
    AsrBackendUnavailable = 9,
    SessionNotFound = 10,
    InternalError = 11,
}

#[derive(Debug, Clone, PartialEq)]
pub enum C2SPacket {
    Hello {
        protocol_version: u16,
        supported_codecs: Vec<AudioCodec>,
        client_version: String,
    },
    SessionStart {
        session_id: i32,
        codec: AudioCodec,
        sample_rate_hz: i32,
        channels: u8,
        frame_duration_ms: u16,
        language_hint: String,
        hotwords: Vec<String>,
    },
    AudioChunk {
        session_id: i32,
        sequence: i32,
        frames: Vec<Vec<u8>>,
        speech_active: bool,
        rms_level: f32,
    },
    EndOfSpeech {
        session_id: i32,
        last_sequence: i32,
    },
    SessionCancel {
        session_id: i32,
        reason: String,
    },
}

#[derive(Debug, Clone, PartialEq)]
pub enum S2CPacket {
    ServerConfig {
        enabled: bool,
        max_phrase_duration_ms: i32,
        cooldown_ms: i32,
        mode: AsrServerMode,
        selected_codec: AudioCodec,
        server_version: String,
        default_language: String,
        available_languages: Vec<String>,
    },
    StateUpdate {
        session_id: i32,
        state: AsrState,
    },
    TranscriptUpdate {
        session_id: i32,
        kind: TranscriptKind,
        segment_id: i32,
        is_session_complete: bool,
        text: String,
    },
    Error {
        session_id: i32,
        code: AsrErrorCode,
        reason: String,
    },
}

struct Cursor<'a> {
    buf: &'a [u8],
    pos: usize,
}

impl<'a> Cursor<'a> {
    fn new(buf: &'a [u8]) -> Self {
        Self { buf, pos: 0 }
    }

    fn remaining(&self) -> usize {
        self.buf.len().saturating_sub(self.pos)
    }

    fn take(&mut self, n: usize) -> Result<&'a [u8], String> {
        if self.pos + n > self.buf.len() {
            return Err(format!(
                "truncated packet at offset {} (need {}, have {})",
                self.pos,
                n,
                self.buf.len().saturating_sub(self.pos)
            ));
        }
        let slice = &self.buf[self.pos..self.pos + n];
        self.pos += n;
        Ok(slice)
    }

    fn read_u8(&mut self) -> Result<u8, String> {
        Ok(self.take(1)?[0])
    }

    fn read_bool(&mut self) -> Result<bool, String> {
        Ok(self.read_u8()? != 0)
    }

    fn read_u16(&mut self) -> Result<u16, String> {
        let b = self.take(2)?;
        Ok(u16::from_be_bytes([b[0], b[1]]))
    }

    fn read_i32(&mut self) -> Result<i32, String> {
        let b = self.take(4)?;
        Ok(i32::from_be_bytes([b[0], b[1], b[2], b[3]]))
    }

    fn read_f32(&mut self) -> Result<f32, String> {
        let b = self.take(4)?;
        Ok(f32::from_be_bytes([b[0], b[1], b[2], b[3]]))
    }

    fn read_string(&mut self) -> Result<String, String> {
        let len = self.read_u16()? as usize;
        if len > MAX_STRING_BYTES {
            return Err(format!("string exceeds max bytes: {len}"));
        }
        let bytes = self.take(len)?;
        String::from_utf8(bytes.to_vec()).map_err(|e| format!("invalid UTF-8: {e}"))
    }
}

pub fn decode_c2s(bytes: &[u8]) -> Result<C2SPacket, String> {
    if bytes.len() < 2 || bytes.len() > MAX_PLUGIN_MESSAGE_BYTES {
        return Err(format!("invalid packet length: {}", bytes.len()));
    }
    let mut cur = Cursor::new(bytes);
    let version = cur.read_u8()?;
    if version != WIRE_FORMAT_VERSION {
        return Err(format!("unsupported wire format version: {version}"));
    }
    let packet_id = cur.read_u8()?;
    match packet_id {
        PACKET_C2S_HELLO => {
            let protocol_version = cur.read_u16()?;
            let codec_count = cur.read_u8()? as usize;
            if codec_count > 16 {
                return Err(format!("invalid codec count: {codec_count}"));
            }
            let mut supported_codecs = Vec::with_capacity(codec_count);
            for _ in 0..codec_count {
                if let Some(c) = AudioCodec::from_wire(cur.read_u8()?) {
                    supported_codecs.push(c);
                }
            }
            let client_version = cur.read_string()?;
            Ok(C2SPacket::Hello {
                protocol_version,
                supported_codecs,
                client_version,
            })
        }
        PACKET_C2S_SESSION_START => {
            let session_id = cur.read_i32()?;
            let codec_id = cur.read_u8()?;
            let codec = AudioCodec::from_wire(codec_id)
                .ok_or_else(|| format!("unknown audio codec: {codec_id}"))?;
            let sample_rate_hz = cur.read_i32()?;
            let channels = cur.read_u8()?;
            let frame_duration_ms = cur.read_u16()?;
            let language_hint = cur.read_string()?;
            let hotwords = if cur.remaining() > 0 {
                let count = cur.read_u8()? as usize;
                if count > MAX_HOTWORDS {
                    return Err(format!("too many hotwords: {count}"));
                }
                let mut list = Vec::with_capacity(count);
                for _ in 0..count {
                    list.push(cur.read_string()?);
                }
                list
            } else {
                Vec::new()
            };
            Ok(C2SPacket::SessionStart {
                session_id,
                codec,
                sample_rate_hz,
                channels,
                frame_duration_ms,
                language_hint,
                hotwords,
            })
        }
        PACKET_C2S_AUDIO_CHUNK => {
            let session_id = cur.read_i32()?;
            let sequence = cur.read_i32()?;
            let speech_active = cur.read_bool()?;
            let rms_level = cur.read_f32()?;
            let frame_count = cur.read_u8()? as usize;
            if frame_count > MAX_OPUS_FRAMES_PER_CHUNK {
                return Err(format!("too many frames in audio chunk: {frame_count}"));
            }
            let mut frames = Vec::with_capacity(frame_count);
            for _ in 0..frame_count {
                let len = cur.read_u16()? as usize;
                if len > MAX_OPUS_FRAME_BYTES {
                    return Err(format!("audio frame exceeds max bytes: {len}"));
                }
                frames.push(cur.take(len)?.to_vec());
            }
            Ok(C2SPacket::AudioChunk {
                session_id,
                sequence,
                frames,
                speech_active,
                rms_level,
            })
        }
        PACKET_C2S_END_OF_SPEECH => Ok(C2SPacket::EndOfSpeech {
            session_id: cur.read_i32()?,
            last_sequence: cur.read_i32()?,
        }),
        PACKET_C2S_SESSION_CANCEL => Ok(C2SPacket::SessionCancel {
            session_id: cur.read_i32()?,
            reason: cur.read_string()?,
        }),
        other => Err(format!("unexpected C2S packetId: 0x{other:02x}")),
    }
}

pub fn encode_s2c(packet: &S2CPacket) -> Vec<u8> {
    let mut out = Vec::with_capacity(96);
    out.push(WIRE_FORMAT_VERSION);
    match packet {
        S2CPacket::ServerConfig {
            enabled,
            max_phrase_duration_ms,
            cooldown_ms,
            mode,
            selected_codec,
            server_version,
            default_language,
            available_languages,
        } => {
            out.push(PACKET_S2C_SERVER_CONFIG);
            out.push(u8::from(*enabled));
            out.extend_from_slice(&max_phrase_duration_ms.to_be_bytes());
            out.extend_from_slice(&cooldown_ms.to_be_bytes());
            out.push(*mode as u8);
            out.push(*selected_codec as u8);
            write_string(&mut out, server_version);
            write_string(&mut out, default_language);
            let capped = available_languages.len().min(MAX_LANGUAGES);
            out.push(capped as u8);
            for lang in &available_languages[..capped] {
                write_string(&mut out, lang);
            }
        }
        S2CPacket::StateUpdate { session_id, state } => {
            out.push(PACKET_S2C_STATE_UPDATE);
            out.extend_from_slice(&session_id.to_be_bytes());
            out.push(*state as u8);
        }
        S2CPacket::TranscriptUpdate {
            session_id,
            kind,
            segment_id,
            is_session_complete,
            text,
        } => {
            out.push(PACKET_S2C_TRANSCRIPT_UPDATE);
            out.extend_from_slice(&session_id.to_be_bytes());
            out.push(*kind as u8);
            out.extend_from_slice(&segment_id.to_be_bytes());
            out.push(u8::from(*is_session_complete));
            write_string(&mut out, text);
        }
        S2CPacket::Error {
            session_id,
            code,
            reason,
        } => {
            out.push(PACKET_S2C_ERROR);
            out.extend_from_slice(&session_id.to_be_bytes());
            out.extend_from_slice(&(*code as u16).to_be_bytes());
            write_string(&mut out, reason);
        }
    }
    out
}

fn write_string(out: &mut Vec<u8>, s: &str) {
    let bytes = s.as_bytes();
    let clamped = bytes.len().min(MAX_STRING_BYTES);
    out.extend_from_slice(&(clamped as u16).to_be_bytes());
    out.extend_from_slice(&bytes[..clamped]);
}

pub fn read_frame<R: Read>(reader: &mut R) -> io::Result<Option<Vec<u8>>> {
    let mut len_buf = [0u8; 4];
    match reader.read_exact(&mut len_buf) {
        Ok(()) => {}
        Err(e) if e.kind() == io::ErrorKind::UnexpectedEof => return Ok(None),
        Err(e) => return Err(e),
    }
    let len = u32::from_be_bytes(len_buf) as usize;
    if len == 0 || len > MAX_PLUGIN_MESSAGE_BYTES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("invalid frame length: {len}"),
        ));
    }
    let mut payload = vec![0u8; len];
    reader.read_exact(&mut payload)?;
    Ok(Some(payload))
}

pub fn write_frame<W: Write>(writer: &mut W, payload: &[u8]) -> io::Result<()> {
    let len = payload.len() as u32;
    writer.write_all(&len.to_be_bytes())?;
    writer.write_all(payload)?;
    writer.flush()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes_c2s_hello_matching_kotlin_codec() {
        // Wire: ver=1, id=0x01, proto=1, count=2, [OPUS=1, PCM=2], str="0.1.0"
        let raw = [
            1, 0x01, 0x00, 0x01, 2, 1, 2, 0x00, 0x05, b'0', b'.', b'1', b'.', b'0',
        ];
        let parsed = decode_c2s(&raw).expect("valid hello");
        assert_eq!(
            parsed,
            C2SPacket::Hello {
                protocol_version: 1,
                supported_codecs: vec![AudioCodec::Opus16kMono, AudioCodec::PcmS16Le16kMono],
                client_version: "0.1.0".into(),
            }
        );
    }

    #[test]
    fn encodes_s2c_transcript_utf8() {
        let bytes = encode_s2c(&S2CPacket::TranscriptUpdate {
            session_id: 7,
            kind: TranscriptKind::Final,
            segment_id: 3,
            is_session_complete: true,
            text: "Привет".into(),
        });
        assert_eq!(bytes[0], WIRE_FORMAT_VERSION);
        assert_eq!(bytes[1], PACKET_S2C_TRANSCRIPT_UPDATE);
        assert_eq!(i32::from_be_bytes([bytes[2], bytes[3], bytes[4], bytes[5]]), 7);
        assert_eq!(bytes[6], 1); // FINAL
        assert_eq!(i32::from_be_bytes([bytes[7], bytes[8], bytes[9], bytes[10]]), 3);
        assert_eq!(bytes[11], 1); // complete
        let str_len = u16::from_be_bytes([bytes[12], bytes[13]]) as usize;
        assert_eq!(&bytes[14..14 + str_len], "Привет".as_bytes());
    }
}
