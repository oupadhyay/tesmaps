use bytes::Bytes;
use wtransport::error::{StreamReadError, StreamWriteError};
use wtransport::{RecvStream, SendStream};

/// Control Bidirectional Stream message types (Phase 0 locked contract).
pub const MSG_TYPE_CONTROL_JSON: u8 = 0x01;
pub const MSG_TYPE_AUDIO_PCM: u8 = 0x02;
pub const MSG_TYPE_TOUCH_BINARY: u8 = 0x10;

/// Video Unidirectional Stream header magic byte.
pub const VIDEO_FRAME_MAGIC: u8 = 0x01;

/// Safety cap for a single inbound Control Bidi frame (4 MiB).
pub const MAX_CONTROL_FRAME_BYTES: usize = 4 * 1024 * 1024;

#[derive(Debug)]
pub enum ControlReadError {
    Stream(StreamReadError),
    UnexpectedEof,
    FrameTooLarge(usize),
}

impl std::fmt::Display for ControlReadError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ControlReadError::Stream(e) => write!(f, "control stream read error: {e}"),
            ControlReadError::UnexpectedEof => write!(f, "unexpected EOF inside control frame"),
            ControlReadError::FrameTooLarge(n) => {
                write!(f, "control frame exceeds max size ({n} > {MAX_CONTROL_FRAME_BYTES})")
            }
        }
    }
}

impl std::error::Error for ControlReadError {}

/// Writes one Control Bidi frame: `[msgType: u8][len: u32 LE][payload]`.
pub async fn write_control_frame(
    send: &mut SendStream,
    msg_type: u8,
    payload: &[u8],
) -> Result<(), StreamWriteError> {
    let len = u32::try_from(payload.len()).unwrap_or(u32::MAX);
    let mut header = [0u8; 5];
    header[0] = msg_type;
    header[1..5].copy_from_slice(&len.to_le_bytes());
    send.write_all(&header).await?;
    if !payload.is_empty() {
        send.write_all(payload).await?;
    }
    Ok(())
}

/// Reads one Control Bidi frame: `[msgType: u8][len: u32 LE][payload]`.
/// Returns `Ok(None)` on clean EOF at a frame boundary.
pub async fn read_control_frame(
    recv: &mut RecvStream,
) -> Result<Option<(u8, Vec<u8>)>, ControlReadError> {
    let mut header = [0u8; 5];
    let mut got = 0usize;
    while got < header.len() {
        match recv.read(&mut header[got..]).await {
            Ok(Some(0)) => continue,
            Ok(Some(n)) => got += n,
            Ok(None) => {
                if got == 0 {
                    return Ok(None);
                }
                return Err(ControlReadError::UnexpectedEof);
            }
            Err(e) => return Err(ControlReadError::Stream(e)),
        }
    }

    let msg_type = header[0];
    let payload_len = u32::from_le_bytes([header[1], header[2], header[3], header[4]]) as usize;
    if payload_len > MAX_CONTROL_FRAME_BYTES {
        return Err(ControlReadError::FrameTooLarge(payload_len));
    }

    let mut payload = vec![0u8; payload_len];
    let mut read_payload = 0usize;
    while read_payload < payload_len {
        match recv.read(&mut payload[read_payload..]).await {
            Ok(Some(0)) => continue,
            Ok(Some(n)) => read_payload += n,
            Ok(None) => return Err(ControlReadError::UnexpectedEof),
            Err(e) => return Err(ControlReadError::Stream(e)),
        }
    }

    Ok(Some((msg_type, payload)))
}

/// Writes one Video Uni frame: `[len: u32 LE][videoFrameBytes]`, without a copy of the frame.
pub async fn write_video_frame(
    send: &mut SendStream,
    video_frame: Bytes,
) -> Result<(), wtransport::quinn::WriteError> {
    let len = u32::try_from(video_frame.len()).unwrap_or(u32::MAX);
    let header = Bytes::copy_from_slice(&len.to_le_bytes());
    // Together, so that the length does not leave in a packet of its own.
    send.quic_stream_mut()
        .write_all_chunks(&mut [header, video_frame])
        .await
}

/// Helper to build a 16-byte aligned Audio PCM payload (`0x02`) per Phase 0 wire contract:
/// `[0]=0x02, [1]=streamId, [2]=codec (0=PCM_S16LE), [3]=flags, [4..8]=u32 LE sampleRate, [8..16]=u64 LE timestampUs`
/// followed by raw `Int16` LE PCM bytes.
pub fn encode_audio_pcm_frame(
    stream_id: u8,
    flags: u8,
    sample_rate: u32,
    timestamp_us: u64,
    pcm_s16le: &[u8],
) -> Vec<u8> {
    let mut out = Vec::with_capacity(16 + pcm_s16le.len());
    out.push(MSG_TYPE_AUDIO_PCM);
    out.push(stream_id);
    out.push(0x00); // codec = PCM_S16LE
    out.push(flags);
    out.extend_from_slice(&sample_rate.to_le_bytes());
    out.extend_from_slice(&timestamp_us.to_le_bytes());
    out.extend_from_slice(pcm_s16le);
    out
}

/// Parsed binary multi-touch payload (`0x10`) for logging/testing.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TouchPointer {
    pub pointer_id: u16,
    pub x_norm: u16,
    pub y_norm: u16,
    pub reserved: u16,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TouchEvent {
    pub action: u8,
    pub action_index: u8,
    pub pointers: Vec<TouchPointer>,
}

pub fn decode_touch_payload(bytes: &[u8]) -> Option<TouchEvent> {
    if bytes.len() < 4 || bytes[0] != MSG_TYPE_TOUCH_BINARY {
        return None;
    }
    let action = bytes[1];
    let action_index = bytes[2];
    let pointer_count = bytes[3] as usize;
    if pointer_count > 10 || bytes.len() < 4 + pointer_count * 8 {
        return None;
    }
    let mut pointers = Vec::with_capacity(pointer_count);
    for i in 0..pointer_count {
        let off = 4 + i * 8;
        pointers.push(TouchPointer {
            pointer_id: u16::from_le_bytes([bytes[off], bytes[off + 1]]),
            x_norm: u16::from_le_bytes([bytes[off + 2], bytes[off + 3]]),
            y_norm: u16::from_le_bytes([bytes[off + 4], bytes[off + 5]]),
            reserved: u16::from_le_bytes([bytes[off + 6], bytes[off + 7]]),
        });
    }
    Some(TouchEvent {
        action,
        action_index,
        pointers,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn audio_frame_header_matches_spec() {
        let pcm = [0x01u8, 0x02, 0x03, 0x04];
        let frame = encode_audio_pcm_frame(1, 0x04, 48_000, 123_456, &pcm);
        assert_eq!(frame.len(), 20);
        assert_eq!(frame[0], 0x02);
        assert_eq!(frame[1], 1);
        assert_eq!(frame[2], 0);
        assert_eq!(frame[3], 0x04);
        assert_eq!(u32::from_le_bytes(frame[4..8].try_into().unwrap()), 48_000);
        assert_eq!(u64::from_le_bytes(frame[8..16].try_into().unwrap()), 123_456);
        assert_eq!(&frame[16..], &pcm);
    }

    #[test]
    fn decode_touch_event_roundtrip() {
        let mut raw = vec![0x10, 0x02, 0x00, 0x01];
        raw.extend_from_slice(&7u16.to_le_bytes());
        raw.extend_from_slice(&32768u16.to_le_bytes());
        raw.extend_from_slice(&16384u16.to_le_bytes());
        raw.extend_from_slice(&0u16.to_le_bytes());

        let parsed = decode_touch_payload(&raw).expect("valid touch payload");
        assert_eq!(parsed.action, 2);
        assert_eq!(parsed.action_index, 0);
        assert_eq!(parsed.pointers.len(), 1);
        assert_eq!(parsed.pointers[0].pointer_id, 7);
        assert_eq!(parsed.pointers[0].x_norm, 32768);
        assert_eq!(parsed.pointers[0].y_norm, 16384);
    }
}
