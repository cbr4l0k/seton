//! Per-IP and per-mailbox token-bucket rate limiter.

use std::collections::HashMap;
use std::hash::Hash;
use std::net::IpAddr;
use std::sync::Mutex;
use std::time::{Duration, Instant};

const MAX_TRACKED_BUCKETS: usize = 16_384;
const IDLE_EVICT_AFTER: Duration = Duration::from_secs(300);

#[derive(Debug, Clone, Copy)]
pub struct RateLimitConfig {
    /// Sustained requests per second allowed per key. Set to `0.0` to disable rate limiting.
    pub requests_per_sec: f64,
    /// Maximum burst capacity per key.
    pub burst: u32,
}

impl Default for RateLimitConfig {
    fn default() -> Self {
        Self {
            requests_per_sec: 30.0,
            burst: 60,
        }
    }
}

#[derive(Debug, Clone)]
struct Bucket {
    tokens: f64,
    last_refill: Instant,
}

struct BucketMap<K> {
    buckets: Mutex<HashMap<K, Bucket>>,
    rps: f64,
    burst: f64,
}

impl<K: Eq + Hash> BucketMap<K> {
    fn new(cfg: RateLimitConfig) -> Self {
        Self {
            buckets: Mutex::new(HashMap::new()),
            rps: cfg.requests_per_sec.max(0.0),
            burst: f64::from(cfg.burst.max(1)),
        }
    }

    fn check(&self, key: K, now: Instant) -> Result<(), u64> {
        if self.rps <= 0.0 {
            return Ok(());
        }

        let mut map = self.buckets.lock().expect("rate limiter mutex poisoned");
        if map.len() >= MAX_TRACKED_BUCKETS && !map.contains_key(&key) {
            map.retain(|_, b| now.saturating_duration_since(b.last_refill) < IDLE_EVICT_AFTER);
            if map.len() >= MAX_TRACKED_BUCKETS {
                map.clear();
            }
        }

        let bucket = map.entry(key).or_insert(Bucket {
            tokens: self.burst,
            last_refill: now,
        });

        let elapsed = now.saturating_duration_since(bucket.last_refill).as_secs_f64();
        bucket.tokens = (bucket.tokens + elapsed * self.rps).min(self.burst);
        bucket.last_refill = now;

        if bucket.tokens >= 1.0 {
            bucket.tokens -= 1.0;
            Ok(())
        } else {
            let needed = 1.0 - bucket.tokens;
            let retry_after = (needed / self.rps).ceil().max(1.0) as u64;
            Err(retry_after)
        }
    }
}

/// Combined per-IP and per-mailbox rate limiter.
pub struct RateLimiter {
    per_ip: BucketMap<IpAddr>,
    per_mailbox: BucketMap<String>,
}

impl RateLimiter {
    pub fn new(per_ip: RateLimitConfig, per_mailbox: RateLimitConfig) -> Self {
        Self {
            per_ip: BucketMap::new(per_ip),
            per_mailbox: BucketMap::new(per_mailbox),
        }
    }

    /// Check the per-IP rate limit. Returns `Err(retry_after_secs)` when exceeded.
    pub fn check_ip(&self, ip: IpAddr) -> Result<(), u64> {
        self.per_ip.check(ip, Instant::now())
    }

    /// Check the per-mailbox rate limit. Returns `Err(retry_after_secs)` when exceeded.
    pub fn check_mailbox(&self, mailbox_id: &str) -> Result<(), u64> {
        self.per_mailbox.check(mailbox_id.to_string(), Instant::now())
    }
}
