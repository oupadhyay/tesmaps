//! Tells the video source when an accepted frame has left the phone.
//!
//! QUIC keeps the bytes of a frame until the car has acknowledged them, and then drops them.
//! Each accepted frame carries a [`Receipt`], and dropping the frame's owner (either a
//! [`crate::video_queue::PooledVideoBuffer`] or a [`Tracked`] `Vec<u8>`) reports delivery once.
//! This makes "exactly once" hold by construction, including for frames evicted by the queue.

use bytes::Bytes;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use tokio::sync::Notify;

/// Counts the frames of one connection that are done (ACKed or evicted) but not reported yet.
#[derive(Default)]
pub struct Deliveries {
    done: AtomicU32,
    /// Accepted frames that are not done yet.
    open: AtomicU32,
    wake: Notify,
    /// Bytes that QUIC holds: not sent yet, or not acknowledged yet.
    in_quic: AtomicU64,
    less_in_quic: Notify,
    /// Locked during a report so that no report of this connection can follow [`Self::close`].
    closed: Mutex<bool>,
}

impl Deliveries {
    pub fn receipt(self: &Arc<Self>) -> Receipt {
        self.open.fetch_add(1, Ordering::AcqRel);
        Receipt(Arc::clone(self))
    }

    /// Whether the car still owes an acknowledgement for any accepted frame.
    pub fn any_open(&self) -> bool {
        self.open.load(Ordering::Acquire) > 0
    }

    /// Bytes of video currently held by QUIC.
    pub fn in_quic(&self) -> u64 {
        self.in_quic.load(Ordering::Acquire)
    }

    /// Waits until QUIC has dropped some video since the last call.
    pub async fn less_in_quic(&self) {
        self.less_in_quic.notified().await;
    }

    /// Counts `data` as being with QUIC until QUIC drops it.
    pub fn hand_over(self: &Arc<Self>, data: Bytes) -> Bytes {
        self.in_quic.fetch_add(data.len() as u64, Ordering::AcqRel);
        Bytes::from_owner(HandedOver {
            data,
            deliveries: Arc::clone(self),
        })
    }

    /// Waits until at least one frame is done.
    pub async fn wait(&self) {
        while self.done.load(Ordering::Acquire) == 0 {
            self.wake.notified().await;
        }
    }

    /// Passes the number of frames that finished since the last call to `report`.
    pub fn report(&self, report: impl FnOnce(u32)) {
        let closed = self.closed.lock().unwrap_or_else(|e| e.into_inner());
        let frames = self.done.swap(0, Ordering::AcqRel);
        if frames > 0 && !*closed {
            report(frames);
        }
    }

    /// After this, no frame of this connection is reported: the next client starts from zero.
    pub fn close(&self) {
        *self.closed.lock().unwrap_or_else(|e| e.into_inner()) = true;
    }
}

/// Reports its frame exactly once when dropped.
pub struct Receipt(Arc<Deliveries>);

impl Drop for Receipt {
    fn drop(&mut self) {
        // QUIC drops frames while holding its internal lock. Only count here and notify the
        // session task so JNI callbacks never run under QUIC's lock.
        self.0.open.fetch_sub(1, Ordering::AcqRel);
        self.0.done.fetch_add(1, Ordering::AcqRel);
        self.0.wake.notify_one();
    }
}

struct HandedOver {
    data: Bytes,
    deliveries: Arc<Deliveries>,
}

impl AsRef<[u8]> for HandedOver {
    fn as_ref(&self) -> &[u8] {
        &self.data
    }
}

impl Drop for HandedOver {
    fn drop(&mut self) {
        self.deliveries
            .in_quic
            .fetch_sub(self.data.len() as u64, Ordering::AcqRel);
        self.deliveries.less_in_quic.notify_one();
    }
}

struct Tracked {
    data: Vec<u8>,
    _receipt: Receipt,
}

impl AsRef<[u8]> for Tracked {
    fn as_ref(&self) -> &[u8] {
        &self.data
    }
}

/// Wraps a raw frame without copying. `receipt` reports when the last piece of it is dropped.
pub fn track(data: Vec<u8>, receipt: Receipt) -> Bytes {
    Bytes::from_owner(Tracked {
        data,
        _receipt: receipt,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reported(deliveries: &Deliveries) -> u32 {
        let mut total = 0;
        deliveries.report(|frames| total += frames);
        total
    }

    #[test]
    fn a_piece_counts_until_quic_drops_it_and_the_frame_until_its_last_piece_is_gone() {
        let deliveries = Arc::new(Deliveries::default());
        let mut frame = track(vec![0; 10], deliveries.receipt());

        let first = deliveries.hand_over(frame.split_to(4));
        let second = deliveries.hand_over(frame);
        assert_eq!(deliveries.in_quic(), 10);

        drop(first);
        assert_eq!(deliveries.in_quic(), 6);
        assert_eq!(reported(&deliveries), 0);

        drop(second);
        assert_eq!(deliveries.in_quic(), 0);
        assert_eq!(reported(&deliveries), 1);
    }

    #[test]
    fn a_frame_is_reported_once_when_its_last_piece_is_gone() {
        let deliveries = Arc::new(Deliveries::default());
        let mut frame = track(vec![1, 2, 3, 4], deliveries.receipt());

        let head = frame.split_to(2);
        drop(head);
        assert_eq!(reported(&deliveries), 0);
        assert!(deliveries.any_open());

        drop(frame);
        assert_eq!(reported(&deliveries), 1);
        assert_eq!(reported(&deliveries), 0);
        assert!(!deliveries.any_open());
    }

    #[test]
    fn nothing_is_reported_after_the_client_is_gone() {
        let deliveries = Arc::new(Deliveries::default());
        let frame = track(vec![1], deliveries.receipt());

        deliveries.close();
        drop(frame);

        assert_eq!(reported(&deliveries), 0);
    }
}
