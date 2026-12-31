//! Wire framing encoders/decoders for WebTransport Video Uni, Control Bidi, Audio PCM,
//! and binary Multi-Touch payloads (streams and unreliable datagrams).

use crate::video_queue::VideoFrameBytes;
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

/// Minimum length of a valid binary touch payload (`[0x10][action][idx][count>=1][8B pointer]`).
pub const MIN_TOUCH_PAYLOAD_BYTES: usize = 12;

/// Maximum touch pointers permitted in a single binary touch event.
pub const MAX_TOUCH_POINTERS: usize = 10;

/// Stack-assembly threshold for single-write Control Bidi frames (covers JSON control + multi-touch).
const CONTROL_STACK_BUF_BYTES: usize = 256;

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
                write!(
                    f,
                    "control frame exceeds max size ({n} > {MAX_CONTROL_FRAME_BYTES})"
                )
            }
        }
    }
}

impl std::error::Error for ControlReadError {}

/// Writes one Control Bidi frame: `[msgType: u8][len: u32 LE][payload]` in a single stream write
/// so header and payload are never split across separate QUIC locks or packets.
pub async fn write_control_frame(
    send: &mut SendStream,
    msg_type: u8,
    payload: &[u8],
) -> Result<(), StreamWriteError> {
    let len = u32::try_from(payload.len()).unwrap_or(u32::MAX);
    let total = 5 + payload.len();
    if total <= CONTROL_STACK_BUF_BYTES {
        let mut buf = [0u8; CONTROL_STACK_BUF_BYTES];
        buf[0] = msg_type;
        buf[1..5].copy_from_slice(&len.to_le_bytes());
        buf[5..total].copy_from_slice(payload);
        send.write_all(&buf[..total]).await?;
    } else {
        let mut buf = Vec::with_capacity(total);
        buf.push(msg_type);
        buf.extend_from_slice(&len.to_le_bytes());
        buf.extend_from_slice(payload);
        send.quic_stream_mut()
            .write_chunk(Bytes::from(buf))
            .await
            .map_err(map_quinn_write_err)?;
    }
    Ok(())
}

/// Writes one Control Bidi frame using a caller-owned scratch buffer to avoid stack zeroing and
/// per-frame heap allocations on the server control+audio writer loop.
pub async fn write_control_frame_with_buf(
    send: &mut SendStream,
    msg_type: u8,
    payload: &[u8],
    scratch: &mut Vec<u8>,
) -> Result<(), StreamWriteError> {
    let len = u32::try_from(payload.len()).unwrap_or(u32::MAX);
    let total = 5 + payload.len();
    if total <= CONTROL_STACK_BUF_BYTES {
        let mut buf = [0u8; CONTROL_STACK_BUF_BYTES];
        buf[0] = msg_type;
        buf[1..5].copy_from_slice(&len.to_le_bytes());
        buf[5..total].copy_from_slice(payload);
        send.write_all(&buf[..total]).await?;
    } else {
        scratch.clear();
        scratch.reserve(total);
        scratch.push(msg_type);
        scratch.extend_from_slice(&len.to_le_bytes());
        scratch.extend_from_slice(payload);
        send.write_all(scratch).await?;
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

/// Buffered Control Bidi reader that drains header + payload (and batched frames like ping + touch)
/// in a single QUIC stream read with zero per-frame heap allocation.
pub struct ControlFrameReader {
    buf: Vec<u8>,
    read_pos: usize,
    write_pos: usize,
}

impl Default for ControlFrameReader {
    fn default() -> Self {
        Self::new()
    }
}

impl ControlFrameReader {
    pub fn new() -> Self {
        Self {
            buf: vec![0u8; 4096],
            read_pos: 0,
            write_pos: 0,
        }
    }

    /// Reads the next Control Bidi frame and invokes `on_frame(msg_type, payload_slice)` with a
    /// zero-copy borrow into the internal buffer. Returns `Ok(false)` on clean EOF.
    pub async fn next_frame<F>(
        &mut self,
        recv: &mut RecvStream,
        mut on_frame: F,
    ) -> Result<bool, ControlReadError>
    where
        F: FnMut(u8, &[u8]),
    {
        loop {
            let avail = self.write_pos - self.read_pos;
            if avail >= 5 {
                let h = &self.buf[self.read_pos..self.read_pos + 5];
                let msg_type = h[0];
                let payload_len = u32::from_le_bytes([h[1], h[2], h[3], h[4]]) as usize;
                if payload_len > MAX_CONTROL_FRAME_BYTES {
                    return Err(ControlReadError::FrameTooLarge(payload_len));
                }
                let frame_len = 5 + payload_len;
                if avail >= frame_len {
                    let payload_start = self.read_pos + 5;
                    let payload_end = self.read_pos + frame_len;
                    self.read_pos = payload_end;
                    on_frame(msg_type, &self.buf[payload_start..payload_end]);
                    if self.read_pos == self.write_pos {
                        self.read_pos = 0;
                        self.write_pos = 0;
                        // Shrink back if a rare oversized control message grew the buffer.
                        if self.buf.len() > 16 * 1024 {
                            self.buf.resize(4096, 0);
                            self.buf.shrink_to(4096);
                        }
                    }
                    return Ok(true);
                }
                self.ensure_capacity(frame_len);
            } else {
                self.compact_if_needed(5);
            }

            match recv.read(&mut self.buf[self.write_pos..]).await {
                Ok(Some(0)) => continue,
                Ok(Some(n)) => self.write_pos += n,
                Ok(None) => {
                    if self.read_pos == self.write_pos {
                        return Ok(false);
                    }
                    return Err(ControlReadError::UnexpectedEof);
                }
                Err(e) => return Err(ControlReadError::Stream(e)),
            }
        }
    }

    fn compact_if_needed(&mut self, min_space: usize) {
        let avail = self.write_pos - self.read_pos;
        if self.read_pos > 0 && self.buf.len() - self.write_pos < min_space {
            if avail > 0 {
                self.buf.copy_within(self.read_pos..self.write_pos, 0);
            }
            self.read_pos = 0;
            self.write_pos = avail;
        }
    }

    fn ensure_capacity(&mut self, required_frame_len: usize) {
        let avail = self.write_pos - self.read_pos;
        if self.read_pos > 0 && self.buf.len() - self.read_pos < required_frame_len {
            if avail > 0 {
                self.buf.copy_within(self.read_pos..self.write_pos, 0);
            }
            self.read_pos = 0;
            self.write_pos = avail;
        }
        if self.buf.len() < required_frame_len {
            self.buf.resize(required_frame_len, 0);
        }
    }
}

/// Writes one Video Uni frame: `[len: u32 LE][videoFrameBytes]` in a single stream write.
pub async fn write_video_frame(
    send: &mut SendStream,
    video_frame: &[u8],
) -> Result<(), StreamWriteError> {
    let len = u32::try_from(video_frame.len()).unwrap_or(u32::MAX);
    let mut framed = Vec::with_capacity(4 + video_frame.len());
    framed.extend_from_slice(&len.to_le_bytes());
    framed.extend_from_slice(video_frame);
    send.quic_stream_mut()
        .write_chunk(Bytes::from(framed))
        .await
        .map_err(map_quinn_write_err)
}

/// Zero-copy write of a pre-framed or chunked video frame onto the Video Uni stream using a single
/// QUIC stream write call.
pub async fn write_video_frame_bytes(
    send: &mut SendStream,
    frame: VideoFrameBytes,
) -> Result<(), StreamWriteError> {
    match frame {
        VideoFrameBytes::Single(chunk) => send
            .quic_stream_mut()
            .write_chunk(chunk)
            .await
            .map_err(map_quinn_write_err),
        VideoFrameBytes::HeaderAndBody(header, body) => {
            let mut chunks = [header, body];
            send.quic_stream_mut()
                .write_all_chunks(&mut chunks)
                .await
                .map_err(map_quinn_write_err)
        }
    }
}

#[inline]
fn map_quinn_write_err(err: wtransport::quinn::WriteError) -> StreamWriteError {
    match err {
        wtransport::quinn::WriteError::Stopped(code) => StreamWriteError::Stopped(
            wtransport::VarInt::try_from_u64(code.into_inner()).unwrap_or_default(),
        ),
        wtransport::quinn::WriteError::ConnectionLost(_)
        | wtransport::quinn::WriteError::ClosedStream => StreamWriteError::NotConnected,
        wtransport::quinn::WriteError::ZeroRttRejected => StreamWriteError::QuicProto,
    }
}

/// Returns true for a 1-byte `[0x00]` keep-alive/probe datagram sent by client heartbeats
/// or server silence probes. Always ignored cleanly in both datagram-touch modes.
#[inline]
pub fn is_heartbeat_datagram(bytes: &[u8]) -> bool {
    bytes == [0x00]
}

/// Validates an inbound WebTransport unreliable datagram carrying a binary touch event (`0x10`).
/// Format matches `encodeTouchPayload`: `[0x10][action][actionIndex][pointerCount][8B * count]`.
#[inline]
pub fn is_valid_touch_datagram(bytes: &[u8]) -> bool {
    if bytes.len() < MIN_TOUCH_PAYLOAD_BYTES || bytes[0] != MSG_TYPE_TOUCH_BINARY {
        return false;
    }
    let pointer_count = bytes[3] as usize;
    (1..=MAX_TOUCH_POINTERS).contains(&pointer_count)
        && bytes.len() >= 4 + pointer_count * 8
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
    if pointer_count > MAX_TOUCH_POINTERS || bytes.len() < 4 + pointer_count * 8 {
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

    #[test]
    fn touch_datagram_validation_accepts_valid_and_rejects_malformed() {
        let valid_1ptr = [0x10u8, 0x02, 0x00, 0x01, 1, 0, 0, 128, 0, 64, 0, 0];
        assert!(is_valid_touch_datagram(&valid_1ptr));

        let mut valid_2ptr = vec![0x10u8, 0x02, 0x00, 0x02];
        valid_2ptr.extend_from_slice(&[0u8; 16]);
        assert!(is_valid_touch_datagram(&valid_2ptr));

        // Too short (<12 bytes)
        assert!(!is_valid_touch_datagram(&[0x10, 0x02, 0x00, 0x01, 0, 0]));
        // Wrong magic byte
        assert!(!is_valid_touch_datagram(&[0x01, 0x02, 0x00, 0x01, 0, 0, 0, 0, 0, 0, 0, 0]));
        // Zero pointers
        assert!(!is_valid_touch_datagram(&[0x10, 0x02, 0x00, 0x00, 0, 0, 0, 0, 0, 0, 0, 0]));
        // Declared 2 pointers (needs 20 bytes) but only 12 bytes present
        assert!(!is_valid_touch_datagram(&[0x10, 0x02, 0x00, 0x02, 0, 0, 0, 0, 0, 0, 0, 0]));
        // Exceeds MAX_TOUCH_POINTERS
        let mut too_many = vec![0x10, 0x02, 0x00, 11];
        too_many.extend_from_slice(&[0u8; 88]);
        assert!(!is_valid_touch_datagram(&too_many));

        // Heartbeat [0x00] datagrams are recognized and never treated as touch events.
        assert!(is_heartbeat_datagram(&[0x00]));
        assert!(!is_heartbeat_datagram(&[]));
        assert!(!is_heartbeat_datagram(&[0x00, 0x00]));
        assert!(!is_valid_touch_datagram(&[0x00]));
    }
}
