use crate::delivery::{track, Deliveries};
use bytes::Bytes;
use std::collections::VecDeque;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use tokio::sync::Notify;

/// Three seconds at 60 fps. A refused frame costs a restart of Android Auto's video, about 0.9 s without a picture, so
/// waiting out a Wi-Fi pause is better. With flow control Android Auto still sends about 8 fps while the car is silent,
/// and the connection ends after 20 s of that: 168 frames with its window, so none is refused.
pub const VIDEO_QUEUE_CAPACITY: usize = 180;
/// One second, as in 0.4.1.
pub const SHORT_VIDEO_QUEUE_CAPACITY: usize = 60;

#[derive(Debug, Clone)]
pub struct VideoPacket {
    /// Dropping the last piece of it reports the frame to `VideoQueue::deliveries`.
    pub data: Bytes,
    pub is_keyframe: bool,
}

struct QueueState {
    packets: VecDeque<VideoPacket>,
    closed: bool,
    waiting_for_keyframe: bool,
}

/// Bounded low-latency video frame queue with IDR (keyframe) prioritization.
///
/// - Never blocks the producer (safe to call from Android MediaCodec/JNI thread).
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
            }),
            notify: Notify::new(),
            dropped_frames: AtomicU64::new(0),
            deliveries: Arc::default(),
        }
    }

    /// The accepted frames that are done: acknowledged by the car, or evicted here.
    pub fn deliveries(&self) -> &Arc<Deliveries> {
        &self.deliveries
    }

    pub fn push(&self, data: Vec<u8>, is_keyframe: bool) -> bool {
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
                self.dropped_frames
                    .fetch_add(removed as u64, Ordering::Relaxed);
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

        let data = track(data, self.deliveries.receipt());
        guard.packets.push_back(VideoPacket { data, is_keyframe });
        drop(guard);
        self.notify.notify_one();
        true
    }

    pub async fn pop(&self) -> Option<VideoPacket> {
        loop {
            let notified = self.notify.notified();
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
            }
            notified.await;
        }
    }

    /// The client is gone: no more frames, and no more reports.
    pub fn close(&self) {
        self.deliveries.close();
        let mut guard = match self.state.lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        guard.closed = true;
        guard.packets.clear();
        drop(guard);
        self.notify.notify_waiters();
    }

    pub fn dropped_count(&self) -> u64 {
        self.dropped_frames.load(Ordering::Relaxed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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
    async fn evicted_and_sent_frames_are_both_reported_and_refused_ones_are_not() {
        let q = VideoQueue::new(2);
        assert!(q.push(vec![1], false));
        assert!(q.push(vec![2], false));
        assert!(!q.push(vec![3], false));
        // The keyframe takes the place of frames 1 and 2.
        assert!(q.push(vec![4], true));
        drop(q.pop().await);

        let mut reported = 0;
        q.deliveries().report(|frames| reported = frames);
        assert_eq!(reported, 3);
    }
}
