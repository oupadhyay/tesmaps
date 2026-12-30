//! Tells the video source when a frame has left the phone.
//!
//! QUIC keeps the bytes of a frame until the car has acknowledged them, and then drops them. So each frame carries a
//! [`Receipt`], and dropping the frame's memory is the report. This makes "exactly once" hold by construction, also
//! for a frame that the queue evicts.

use bytes::Bytes;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use tokio::sync::Notify;

/// Counts the frames of one connection that are done but not reported yet.
#[derive(Default)]
pub struct Deliveries {
    done: AtomicU32,
    /// Accepted frames that are not done.
    open: AtomicU32,
    wake: Notify,
    /// Locked during a report, so that no report of this connection can follow `close`.
    closed: Mutex<bool>,
}

impl Deliveries {
    pub fn receipt(self: &Arc<Self>) -> Receipt {
        self.open.fetch_add(1, Ordering::AcqRel);
        Receipt(Arc::clone(self))
    }

    /// Whether the car still owes an acknowledgement.
    pub fn any_open(&self) -> bool {
        self.open.load(Ordering::Acquire) > 0
    }

    /// Waits until at least one frame is done.
    pub async fn wait(&self) {
        while self.done.load(Ordering::Acquire) == 0 {
            self.wake.notified().await;
        }
    }

    /// Passes the number of frames that are done since the last call to `report`.
    pub fn report(&self, report: impl FnOnce(u32)) {
        let closed = self.closed.lock().unwrap_or_else(|e| e.into_inner());
        let frames = self.done.swap(0, Ordering::AcqRel);
        if frames > 0 && !*closed {
            report(frames);
        }
    }

    /// After this no frame of this connection is reported: the next client starts from zero.
    pub fn close(&self) {
        *self.closed.lock().unwrap_or_else(|e| e.into_inner()) = true;
    }
}

/// Reports its frame when dropped.
pub struct Receipt(Arc<Deliveries>);

impl Drop for Receipt {
    fn drop(&mut self) {
        // QUIC drops frames while it holds its lock. So only count here, and call the video source from the task.
        self.0.open.fetch_sub(1, Ordering::AcqRel);
        self.0.done.fetch_add(1, Ordering::AcqRel);
        self.0.wake.notify_one();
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

/// The frame without a copy. `receipt` reports when the last piece of it is dropped.
pub fn track(data: Vec<u8>, receipt: Receipt) -> Bytes {
    Bytes::from_owner(Tracked { data, _receipt: receipt })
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
