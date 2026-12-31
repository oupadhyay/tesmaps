//! Bounded low-latency video frame queue with IDR prioritization, fast-path pop,
//! pre-framed pooled buffers for zero-copy QUIC streaming, and exact-once delivery receipts.

use crate::delivery::{track, Deliveries, Receipt};
use bytes::{BufMut, Bytes, BytesMut};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use tokio::sync::Notify;

/// One second at 60 fps (0.4.1 default when `long_queue = false`).
pub const SHORT_VIDEO_QUEUE_CAPACITY: usize = 60;

/// Three seconds at 60 fps (enabled when `long_queue = true`).
/// With flow control Android Auto sends ~8 fps during silence and the QUIC connection times out
/// after 20 s (~168 frames with its window), so 180 frames avoids refusing any frame mid-outage.
pub const LONG_VIDEO_QUEUE_CAPACITY: usize = 180;

/// Default queue capacity (matches 0.4.1 [`SHORT_VIDEO_QUEUE_CAPACITY`]).
pub const VIDEO_QUEUE_CAPACITY: usize = SHORT_VIDEO_QUEUE_CAPACITY;

/// Length in bytes of the little-endian u32 video frame length prefix on the Video Uni stream.
pub const VIDEO_FRAME_PREFIX_LEN: usize = 4;

/// Maximum number of recycled video frame buffers retained per session pool.
const MAX_POOLED_BUFFERS: usize = 32;

/// Maximum capacity of an individual buffer eligible for recycling (256 KiB).
/// Oversized outlier frames are freed rather than pinning RSS.
const MAX_RETAINED_BUFFER_CAP: usize = 256 * 1024;

#[derive(Debug, Clone)]
pub struct VideoPacket {
    /// Dropping the last clone/slice of `data` reports delivery to [`VideoQueue::deliveries`].
    pub data: Bytes,
    pub is_keyframe: bool,
}

/// Ready-to-write QUIC stream chunk(s) representing `[len: u32 LE][videoFrameBytes]`.
#[derive(Debug)]
pub enum VideoFrameBytes {
    /// Pre-framed contiguous `[len: u32 LE][payload]` buffer (e.g. pooled JNI slice).
    Single(Bytes),
    /// Un-prefixed owned payload paired with a 4-byte LE length prefix from a slab.
    HeaderAndBody(Bytes, Bytes),
}

struct VideoBufferPool {
    buffers: Mutex<Vec<Vec<u8>>>,
}

impl VideoBufferPool {
    fn new() -> Self {
        Self {
            buffers: Mutex::new(Vec::with_capacity(MAX_POOLED_BUFFERS)),
        }
    }

    fn checkout(self: &Arc<Self>, payload_len: usize) -> PooledVideoBuffer {
        let total_len = VIDEO_FRAME_PREFIX_LEN + payload_len;
        let mut buf = {
            let mut guard = self.buffers.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(idx) = guard.iter().position(|v| v.capacity() >= total_len) {
                guard.swap_remove(idx)
            } else {
                guard.pop().unwrap_or_default()
            }
        };

        // Keep previously initialized bytes intact to avoid re-zeroing 64 KiB on every frame.
        // Only grow (zero-filling the new tail once) when exceeding the buffer's high-water mark.
        if buf.len() < total_len {
            buf.resize(total_len, 0);
        }

        let len_u32 = u32::try_from(payload_len).unwrap_or(u32::MAX);
        buf[..VIDEO_FRAME_PREFIX_LEN].copy_from_slice(&len_u32.to_le_bytes());

        PooledVideoBuffer {
            buf,
            len: total_len,
            pool: Arc::clone(self),
            receipt: None,
        }
    }

    fn recycle(&self, buf: Vec<u8>) {
        let cap = buf.capacity();
        if cap == 0 || cap > MAX_RETAINED_BUFFER_CAP {
            return;
        }
        let mut guard = self.buffers.lock().unwrap_or_else(|e| e.into_inner());
        if guard.len() < MAX_POOLED_BUFFERS {
            guard.push(buf);
        }
    }

    fn len(&self) -> usize {
        self.buffers.lock().unwrap_or_else(|e| e.into_inner()).len()
    }
}

/// A pre-framed `[len: u32 LE][payload]` video buffer backed by a session-scoped [`VideoBufferPool`].
///
/// Implements [`AsRef<[u8]>`] so it can be handed directly to `bytes::Bytes::from_owner` with zero
/// payload copy; when QUIC finishes retransmitting and drops the last `Bytes` slice (or if the queue
/// evicts the frame), the underlying `Vec<u8>` is recycled back into the pool and the optional
/// [`Receipt`] reports delivery exactly once.
pub struct PooledVideoBuffer {
    buf: Vec<u8>,
    len: usize,
    pool: Arc<VideoBufferPool>,
    receipt: Option<Receipt>,
}

impl PooledVideoBuffer {
    /// Mutable slice covering only the payload region (bytes `[4..4+payload_len]`).
    #[inline]
    pub fn payload_mut(&mut self) -> &mut [u8] {
        &mut self.buf[VIDEO_FRAME_PREFIX_LEN..self.len]
    }

    /// Read-only view of the full pre-framed packet (`[4B len LE][payload]`).
    #[inline]
    pub fn as_framed_slice(&self) -> &[u8] {
        &self.buf[..self.len]
    }

    /// Payload length in bytes (excluding the 4-byte length prefix).
    #[inline]
    pub fn payload_len(&self) -> usize {
        self.len.saturating_sub(VIDEO_FRAME_PREFIX_LEN)
    }

    #[inline]
    fn attach_receipt(&mut self, receipt: Receipt) {
        self.receipt = Some(receipt);
    }
}

impl AsRef<[u8]> for PooledVideoBuffer {
    #[inline]
    fn as_ref(&self) -> &[u8] {
        &self.buf[..self.len]
    }
}

impl Drop for PooledVideoBuffer {
    fn drop(&mut self) {
        let buf = std::mem::take(&mut self.buf);
        self.pool.recycle(buf);
        // `self.receipt` drops automatically after `buf` is already back in the pool,
        // so the next frame triggered by `on_video_delivered` hits the warm pool.
    }
}

enum PendingPayload {
    Raw(Vec<u8>),
    PreFramed(PooledVideoBuffer),
}

enum VideoPayload {
    Raw(Bytes),
    PreFramed(PooledVideoBuffer),
}

struct QueueEntry {
    payload: VideoPayload,
    is_keyframe: bool,
}

struct QueueState {
    packets: VecDeque<QueueEntry>,
    closed: bool,
    waiting_for_keyframe: bool,
    /// True while the single consumer task (`video_task`) is parked inside `pop_entry_slow`.
    /// Single-consumer (MPSC) invariant: only one consumer may await `pop`/`pop_bytes` at a time.
    consumer_waiting: bool,
}

/// Bounded low-latency video frame queue with IDR (keyframe) prioritization.
///
/// - **MPSC (single-consumer):** safe for concurrent producers (e.g. Android MediaCodec/JNI
///   threads), with a single consumer task draining frames via [`Self::pop`] or [`Self::pop_bytes`].
/// - Never blocks the producer.
/// - When full:
///   - Incoming keyframe (`is_keyframe == true`): drops all queued non-keyframe (delta)
///     frames first so the IDR jumps ahead with minimal latency (if still full of keyframes,
///     evicts the oldest keyframe).
///   - Incoming delta (`is_keyframe == false`): drops queued/incoming delta to keep latency
///     strictly bounded without evicting any queued keyframe. Later deltas depend on the dropped
///     one, so they are refused too until the next keyframe.
pub struct VideoQueue {
    capacity: usize,
    state: Mutex<QueueState>,
    notify: Notify,
    dropped_frames: AtomicU64,
    pool: Arc<VideoBufferPool>,
    deliveries: Arc<Deliveries>,
}

impl VideoQueue {
    pub fn new(capacity: usize) -> Self {
        let cap = capacity.max(1);
        Self {
            capacity: cap,
            state: Mutex::new(QueueState {
                packets: VecDeque::with_capacity(cap),
                closed: false,
                waiting_for_keyframe: false,
                consumer_waiting: false,
            }),
            notify: Notify::new(),
            dropped_frames: AtomicU64::new(0),
            pool: Arc::new(VideoBufferPool::new()),
            deliveries: Arc::default(),
        }
    }

    /// Configured frame capacity of this queue (`60` or `180`).
    pub fn capacity(&self) -> usize {
        self.capacity
    }

    /// Accepted frames that are finished (ACKed by the car or evicted from the queue).
    pub fn deliveries(&self) -> &Arc<Deliveries> {
        &self.deliveries
    }

    /// Checks whether an incoming frame will be accepted BEFORE checking out a buffer or copying
    /// payload bytes (e.g. JNI `GetByteArrayRegion`).
    ///
    /// If the queue is closed, returns `false`. If the frame is a delta that would be dropped
    /// (because the queue is full or waiting for a keyframe), records the drop immediately and
    /// sets `waiting_for_keyframe = true`, returning `false` so callers skip the 60 KB payload copy.
    /// Refused frames never allocate a [`Receipt`] and are never reported as delivered.
    pub fn reserve_or_drop(&self, is_keyframe: bool) -> bool {
        let mut guard = match self.state.lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        if guard.closed {
            return false;
        }
        if !is_keyframe && (guard.waiting_for_keyframe || guard.packets.len() >= self.capacity) {
            guard.waiting_for_keyframe = true;
            self.dropped_frames.fetch_add(1, Ordering::Relaxed);
            return false;
        }
        true
    }

    /// Checks out a recycled pre-framed buffer sized for `payload_len` bytes, with the 4-byte LE
    /// length prefix already written at `[0..4]`.
    pub fn checkout_prefixed(&self, payload_len: usize) -> PooledVideoBuffer {
        self.pool.checkout(payload_len)
    }

    /// Pushes an un-prefixed video frame payload into the queue.
    pub fn push(&self, data: Vec<u8>, is_keyframe: bool) -> bool {
        self.push_entry(PendingPayload::Raw(data), is_keyframe)
    }

    /// Pushes a pre-framed `[len: u32 LE][payload]` buffer obtained from [`Self::checkout_prefixed`].
    /// If the frame is refused, the buffer recycles without a delivery report; if accepted and
    /// later ACKed or evicted, the buffer recycles AND reports delivery exactly once.
    pub fn push_prefixed(&self, framed: PooledVideoBuffer, is_keyframe: bool) -> bool {
        self.push_entry(PendingPayload::PreFramed(framed), is_keyframe)
    }

    fn push_entry(&self, pending: PendingPayload, is_keyframe: bool) -> bool {
        let mut guard = match self.state.lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        if guard.closed {
            return false;
        }

        if is_keyframe {
            if std::mem::take(&mut guard.waiting_for_keyframe) {
                // The queued deltas are now stale and would only crowd out the frames after this IDR.
                let before = guard.packets.len();
                guard.packets.retain(|p| p.is_keyframe);
                let removed = before - guard.packets.len();
                if removed > 0 {
                    self.dropped_frames
                        .fetch_add(removed as u64, Ordering::Relaxed);
                }
            }
        } else if guard.waiting_for_keyframe {
            self.dropped_frames.fetch_add(1, Ordering::Relaxed);
            return false;
        }

        if guard.packets.len() >= self.capacity {
            if is_keyframe {
                // Drop all queued non-keyframe (delta) frames so IDR jumps ahead immediately.
                let before = guard.packets.len();
                guard.packets.retain(|p| p.is_keyframe);
                let removed = before - guard.packets.len();
                if removed > 0 {
                    self.dropped_frames
                        .fetch_add(removed as u64, Ordering::Relaxed);
                }
                // If queue is still full (all keyframes), evict the oldest keyframe.
                if guard.packets.len() >= self.capacity {
                    guard.packets.pop_front();
                    self.dropped_frames.fetch_add(1, Ordering::Relaxed);
                }
            } else {
                // Queue is full and incoming frame is a delta frame: drop it rather than
                // evicting keyframes or corrupting an already-queued P-frame chain.
                guard.waiting_for_keyframe = true;
                self.dropped_frames.fetch_add(1, Ordering::Relaxed);
                return false;
            }
        }

        // Attach a delivery receipt only after the frame is guaranteed accepted.
        let receipt = self.deliveries.receipt();
        let payload = match pending {
            PendingPayload::Raw(data) => VideoPayload::Raw(track(data, receipt)),
            PendingPayload::PreFramed(mut framed) => {
                framed.attach_receipt(receipt);
                VideoPayload::PreFramed(framed)
            }
        };

        guard.packets.push_back(QueueEntry {
            payload,
            is_keyframe,
        });
        let should_wake = std::mem::replace(&mut guard.consumer_waiting, false);
        drop(guard);
        if should_wake {
            self.notify.notify_one();
        }
        true
    }

    #[inline]
    fn try_pop_entry(&self) -> Result<QueueEntry, bool> {
        let mut guard = match self.state.lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        if let Some(pkt) = guard.packets.pop_front() {
            Ok(pkt)
        } else {
            Err(guard.closed)
        }
    }

    #[cold]
    async fn pop_entry_slow(&self) -> Option<QueueEntry> {
        // Register into the Notify waitlist before re-checking queue state so no
        // push/close wakeup can ever be lost between unlocking and awaiting.
        loop {
            let notified = self.notify.notified();
            tokio::pin!(notified);
            if notified.as_mut().enable() {
                match self.try_pop_entry() {
                    Ok(pkt) => return Some(pkt),
                    Err(true) => return None,
                    Err(false) => continue,
                }
            }
            {
                let mut guard = match self.state.lock() {
                    Ok(g) => g,
                    Err(poisoned) => poisoned.into_inner(),
                };
                if let Some(pkt) = guard.packets.pop_front() {
                    return Some(pkt);
                }
                if guard.closed {
                    return None;
                }
                guard.consumer_waiting = true;
            }
            notified.await;
        }
    }

    #[inline]
    async fn pop_entry(&self) -> Option<QueueEntry> {
        match self.try_pop_entry() {
            Ok(pkt) => Some(pkt),
            Err(true) => None,
            Err(false) => self.pop_entry_slow().await,
        }
    }

    /// Dequeues the next [`VideoPacket`] without copying payload bytes.
    ///
    /// Precondition: single consumer only (`VideoQueue` is MPSC; concurrent `pop`/`pop_bytes`
    /// callers are not supported because `consumer_waiting` tracks one waiting consumer).
    pub async fn pop(&self) -> Option<VideoPacket> {
        let entry = self.pop_entry().await?;
        let data = match entry.payload {
            VideoPayload::Raw(bytes) => bytes,
            VideoPayload::PreFramed(framed) => {
                Bytes::from_owner(framed).slice(VIDEO_FRAME_PREFIX_LEN..)
            }
        };
        Some(VideoPacket {
            data,
            is_keyframe: entry.is_keyframe,
        })
    }

    /// Pops the next frame ready for zero-copy QUIC `write_chunk` / `write_all_chunks`.
    /// Uses `header_slab` to amortize 4-byte length prefixes for un-prefixed `Raw` frames.
    ///
    /// Precondition: single consumer only (`VideoQueue` is MPSC).
    pub async fn pop_bytes(&self, header_slab: &mut BytesMut) -> Option<VideoFrameBytes> {
        let entry = self.pop_entry().await?;
        match entry.payload {
            VideoPayload::PreFramed(framed) => Some(VideoFrameBytes::Single(Bytes::from_owner(
                framed,
            ))),
            VideoPayload::Raw(body) => {
                let len = u32::try_from(body.len()).unwrap_or(u32::MAX);
                if header_slab.capacity() < VIDEO_FRAME_PREFIX_LEN {
                    *header_slab = BytesMut::with_capacity(4096);
                }
                header_slab.put_u32_le(len);
                let header = header_slab.split().freeze();
                Some(VideoFrameBytes::HeaderAndBody(header, body))
            }
        }
    }

    /// Closes the queue and suppresses any subsequent delivery reports for this connection.
    pub fn close(&self) {
        self.deliveries.close();
        let drained = {
            let mut guard = match self.state.lock() {
                Ok(g) => g,
                Err(poisoned) => poisoned.into_inner(),
            };
            guard.closed = true;
            guard.consumer_waiting = false;
            std::mem::take(&mut guard.packets)
        };
        drop(drained);
        self.notify.notify_waiters();
    }

    pub fn dropped_count(&self) -> u64 {
        self.dropped_frames.load(Ordering::Relaxed)
    }

    /// Returns the number of buffers currently cached in the session buffer pool.
    pub fn pooled_buffer_count(&self) -> usize {
        self.pool.len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reported(q: &VideoQueue) -> u32 {
        let mut total = 0;
        q.deliveries().report(|frames| total += frames);
        total
    }

    #[tokio::test]
    async fn idr_drops_queued_deltas_when_full() {
        let q = VideoQueue::new(4);
        assert!(q.push(vec![1], false));
        assert!(q.push(vec![2], false));
        assert!(q.push(vec![3], false));
        assert!(q.push(vec![4], false));
        // Delta when full is dropped.
        assert!(!q.push(vec![5], false));
        assert_eq!(q.dropped_count(), 1);

        // Keyframe when full evicts all 4 queued deltas and enqueues cleanly.
        assert!(q.push(vec![99], true));
        assert_eq!(q.dropped_count(), 5);

        let pkt = q.pop().await.expect("idr frame");
        assert!(pkt.is_keyframe);
        assert_eq!(pkt.data, vec![99]);
    }

    #[tokio::test]
    async fn idr_preserves_earlier_keyframe_and_drops_deltas() {
        let q = VideoQueue::new(4);
        assert!(q.push(vec![10], true));
        assert!(q.push(vec![11], false));
        assert!(q.push(vec![12], false));
        assert!(q.push(vec![13], false));

        // Incoming IDR drops the 3 deltas, preserving keyframe 10 and appending keyframe 20.
        assert!(q.push(vec![20], true));
        assert_eq!(q.dropped_count(), 3);

        assert_eq!(q.pop().await.unwrap().data, vec![10]);
        assert_eq!(q.pop().await.unwrap().data, vec![20]);
    }

    #[tokio::test]
    async fn refuses_deltas_after_a_drop_until_the_next_keyframe() {
        let q = VideoQueue::new(2);
        assert!(q.push(vec![1], true));
        assert!(q.push(vec![2], false));
        assert!(!q.push(vec![3], false));
        assert_eq!(q.pop().await.unwrap().data, vec![1]);
        // There is room again, but frame 4 depends on the dropped frame 3.
        assert!(!q.push(vec![4], false));
        assert!(q.push(vec![5], true));
        assert!(q.push(vec![6], false));
        assert_eq!(q.dropped_count(), 3);
        assert_eq!(q.pop().await.unwrap().data, vec![5]);
        assert_eq!(q.pop().await.unwrap().data, vec![6]);
    }

    #[tokio::test]
    async fn holds_a_half_second_burst_without_a_drop() {
        let q = VideoQueue::new(VIDEO_QUEUE_CAPACITY);
        for i in 0..30 {
            assert!(q.push(vec![i], i == 0));
        }
        assert_eq!(q.dropped_count(), 0);
        for i in 0..30 {
            assert_eq!(q.pop().await.unwrap().data, vec![i]);
        }
    }

    #[tokio::test]
    async fn closed_queue_rejects_pushes_and_wakes_consumer() {
        let q = VideoQueue::new(4);
        q.close();
        assert!(!q.push(vec![1], true));
        assert!(q.pop().await.is_none());
    }

    #[tokio::test]
    async fn pooled_prefixed_buffers_recycle_and_report_deliveries_exactly_once() {
        let q = VideoQueue::new(2);
        let mut slab = BytesMut::with_capacity(64);

        // Checkout, fill payload, enqueue, pop as Bytes, then drop Bytes -> buffer returns to pool
        // AND delivery is reported exactly once.
        let mut b1 = q.checkout_prefixed(6);
        b1.payload_mut().copy_from_slice(&[1, 2, 3, 4, 5, 6]);
        let ptr1 = b1.as_framed_slice().as_ptr();
        assert!(q.push_prefixed(b1, true));
        assert_eq!(reported(&q), 0);

        let framed = q.pop_bytes(&mut slab).await.expect("frame");
        match framed {
            VideoFrameBytes::Single(mut bytes) => {
                assert_eq!(&bytes[..4], &6u32.to_le_bytes());
                assert_eq!(&bytes[4..], &[1, 2, 3, 4, 5, 6]);
                // Split into two pieces: neither pool recycle nor delivery happens until last slice drops.
                let head = bytes.split_to(4);
                drop(head);
                assert_eq!(q.pooled_buffer_count(), 0);
                assert_eq!(reported(&q), 0);
                drop(bytes);
            }
            VideoFrameBytes::HeaderAndBody(..) => panic!("expected Single pre-framed chunk"),
        }
        assert_eq!(q.pooled_buffer_count(), 1);
        assert_eq!(reported(&q), 1);
        assert_eq!(reported(&q), 0);

        // Next checkout reuses the exact same backing allocation without reallocating.
        let mut b2 = q.checkout_prefixed(4);
        b2.payload_mut().copy_from_slice(&[9, 8, 7, 6]);
        assert_eq!(b2.as_framed_slice().as_ptr(), ptr1);
        assert_eq!(q.pooled_buffer_count(), 0);
        assert!(q.push_prefixed(b2, false));

        // Fill queue and trigger a delta refusal -> dropped buffer recycles, NO delivery reported!
        let b3 = q.checkout_prefixed(4);
        assert!(q.push_prefixed(b3, false));
        let b4 = q.checkout_prefixed(4);
        assert!(!q.push_prefixed(b4, false));
        assert_eq!(q.pooled_buffer_count(), 1);
        assert_eq!(reported(&q), 0);

        // Incoming IDR evicts the 2 queued deltas -> both recycle AND report delivery (2).
        let b5 = q.checkout_prefixed(4);
        assert!(q.push_prefixed(b5, true));
        assert_eq!(reported(&q), 2);
        assert_eq!(q.pooled_buffer_count(), 2);

        // Closing drains remaining queued buffer back to pool WITHOUT reporting delivery.
        q.close();
        assert_eq!(q.pooled_buffer_count(), 3);
        assert_eq!(reported(&q), 0);
    }

    #[tokio::test]
    async fn evicted_and_sent_frames_are_both_reported_and_refused_ones_are_not() {
        let q = VideoQueue::new(2);
        assert!(q.push(vec![1], false));
        assert!(q.push(vec![2], false));
        assert!(!q.push(vec![3], false));
        // The keyframe evicts frames 1 and 2.
        assert!(q.push(vec![4], true));
        drop(q.pop().await);

        assert_eq!(reported(&q), 3);
        assert_eq!(reported(&q), 0);
    }

    #[tokio::test]
    async fn concurrent_push_pop_has_no_lost_wakeups() {
        let q = Arc::new(VideoQueue::new(VIDEO_QUEUE_CAPACITY));
        let qc = Arc::clone(&q);
        let consumer = tokio::spawn(async move {
            let mut got = 0usize;
            while let Some(pkt) = qc.pop().await {
                assert_eq!(pkt.data.len(), 4);
                got += 1;
                if got == 500 {
                    break;
                }
            }
            got
        });

        for i in 0u32..500 {
            // Interleave yields so consumer frequently hits the empty slow path.
            if i % 7 == 0 {
                tokio::task::yield_now().await;
            }
            assert!(q.push(i.to_le_bytes().to_vec(), i % 30 == 0));
        }

        let got = tokio::time::timeout(std::time::Duration::from_secs(5), consumer)
            .await
            .expect("no lost wakeup timeout")
            .expect("consumer join");
        assert_eq!(got, 500);
    }

    #[tokio::test]
    async fn reserve_or_drop_skips_copy_on_full_and_waiting_deltas() {
        let q = VideoQueue::new(2);
        assert!(q.reserve_or_drop(true));
        assert!(q.push(vec![1], true));
        assert!(q.reserve_or_drop(false));
        assert!(q.push(vec![2], false));

        // Queue is now full: delta must be rejected before checkout/copy and counted once,
        // with zero delivery reports.
        assert!(!q.reserve_or_drop(false));
        assert_eq!(q.dropped_count(), 1);
        assert_eq!(reported(&q), 0);

        // Even after draining one slot, waiting_for_keyframe rejects further deltas cleanly.
        assert_eq!(q.pop().await.unwrap().data, vec![1]);
        assert_eq!(reported(&q), 1);
        assert!(!q.reserve_or_drop(false));
        assert_eq!(q.dropped_count(), 2);
        assert_eq!(reported(&q), 0);

        // Keyframe is accepted and clears waiting_for_keyframe upon push.
        assert!(q.reserve_or_drop(true));
        assert!(q.push(vec![3], true));
        assert!(q.reserve_or_drop(false));

        // Closed queue returns false without incrementing dropped_count.
        q.close();
        let drops_before_close = q.dropped_count();
        assert!(!q.reserve_or_drop(true));
        assert_eq!(q.dropped_count(), drops_before_close);
    }

    #[test]
    fn queue_capacity_constants_match_contract() {
        assert_eq!(SHORT_VIDEO_QUEUE_CAPACITY, 60);
        assert_eq!(LONG_VIDEO_QUEUE_CAPACITY, 180);
        assert_eq!(VIDEO_QUEUE_CAPACITY, SHORT_VIDEO_QUEUE_CAPACITY);
    }
}
