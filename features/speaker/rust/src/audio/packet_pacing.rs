use super::laud::{FRAMES_PER_PACKET, TARGET_SAMPLE_RATE};
use std::time::Duration;
use tokio::time::Instant;

const PACKET_INTERVAL: Duration =
    Duration::from_nanos(FRAMES_PER_PACKET as u64 * 1_000_000_000 / TARGET_SAMPLE_RATE as u64);

fn send_deadline(next: Instant, now: Instant) -> Instant {
    // Keep the capture rate through small timer overruns. Reset after a full missed slot.
    if now >= next + PACKET_INTERVAL {
        return now;
    }
    next
}

#[cfg(windows)]
pub(super) use sender::PacketSender;

#[cfg(windows)]
mod sender {
    use super::*;
    use std::sync::Arc;
    use tokio::{runtime::Handle, sync::mpsc, task::JoinHandle};
    use wirewave_core_stream::{ChannelId, UdpDataChannel};

    const QUEUE_CAPACITY: usize = 8;
    const MAX_PACKET_AGE: Duration = Duration::from_millis(40);
    type QueuedPacket = (Instant, Vec<u8>);

    pub(in crate::audio) struct PacketSender {
        tx: mpsc::Sender<QueuedPacket>,
        worker: JoinHandle<()>,
        queue_drops: u64,
    }

    impl PacketSender {
        pub(in crate::audio) fn start(channel: Arc<UdpDataChannel>, runtime: &Handle) -> Self {
            let (tx, mut rx) = mpsc::channel::<QueuedPacket>(QUEUE_CAPACITY);
            let worker = runtime.spawn(async move {
                let mut next = Instant::now();
                let mut expired = 0u64;
                let mut failed = 0u64;
                while let Some((queued_at, packet)) = rx.recv().await {
                    let deadline = send_deadline(next, Instant::now());
                    if deadline > Instant::now() {
                        tokio::time::sleep_until(deadline).await;
                    }
                    let now = Instant::now();
                    if now.duration_since(queued_at) >= MAX_PACKET_AGE {
                        expired += 1;
                        if expired.is_power_of_two() {
                            tracing::warn!(expired, "Speaker UDP packets expired in send queue");
                        }
                        continue;
                    }
                    next = send_deadline(deadline, now) + PACKET_INTERVAL;
                    if let Err(error) = channel.send_datagram(ChannelId::Speaker, &packet).await {
                        failed += 1;
                        if failed.is_power_of_two() {
                            tracing::warn!(failed, %error, "Speaker UDP send failed");
                        }
                    }
                }
            });
            Self {
                tx,
                worker,
                queue_drops: 0,
            }
        }

        pub(in crate::audio) fn enqueue(&mut self, packet: Vec<u8>) {
            if self.tx.try_send((Instant::now(), packet)).is_err() {
                self.queue_drops += 1;
                if self.queue_drops.is_power_of_two() {
                    tracing::warn!(dropped = self.queue_drops, "Speaker UDP enqueue failed");
                }
            }
        }
    }

    impl Drop for PacketSender {
        fn drop(&mut self) {
            self.worker.abort();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn waits_between_packets_and_does_not_catch_up_in_a_burst() {
        let first = tokio::time::Instant::now();
        let next = first + PACKET_INTERVAL;
        assert_eq!(send_deadline(next, first), next);
        assert_eq!(send_deadline(next, next + Duration::from_millis(1)), next);

        let after_stall = next + std::time::Duration::from_millis(20);
        assert_eq!(send_deadline(next, after_stall), after_stall);
    }
}
