//! Mailbox v1 cryptography. See docs/sync-mailbox-spec.md §5.3–5.4.
use std::num::{NonZeroU32, NonZeroU64};

use chacha20poly1305::{
    KeyInit, XChaCha20Poly1305,
    aead::{Aead, Payload},
};
use hkdf::Hkdf;
use hmac::{Hmac, Mac};
use sha2::{Digest, Sha256};
use zeroize::{ZeroizeOnDrop, Zeroizing};

#[derive(Debug, thiserror::Error, PartialEq, Eq)]
pub enum CryptoError {
    #[error("OS randomness unavailable")]
    Randomness,
    #[error("invalid mailbox envelope")]
    InvalidEnvelope,
    #[error("unsupported mailbox envelope version {0}")]
    UnsupportedEnvelopeVersion(u8),
    #[error("unexpected or obsolete mailbox key epoch")]
    InvalidEpoch,
    #[error("mailbox authentication failed")]
    Authentication,
    #[error("image digest mismatch")]
    BlobMismatch,
    #[error("mailbox encryption failed")]
    Encryption,
}

#[derive(ZeroizeOnDrop)]
pub struct RootSecret([u8; 32]);

impl RootSecret {
    pub fn generate() -> Result<Self, CryptoError> {
        let mut secret = Self([0; 32]);
        getrandom::fill(&mut secret.0).map_err(|_| CryptoError::Randomness)?;
        Ok(secret)
    }

    pub fn from_bytes(bytes: [u8; 32]) -> Self {
        Self(bytes)
    }

    /// Only for pairing, recovery and local secure storage.
    pub fn as_bytes(&self) -> &[u8; 32] {
        &self.0
    }

    pub fn derive(&self, mailbox: [u8; 16], epoch: NonZeroU32) -> MailboxKeys {
        let mut master = Zeroizing::new([0; 32]);
        Hkdf::<Sha256>::new(Some(&mailbox), &self.0)
            .expand_multi_info(
                &[b"seton/v1/epoch/", &epoch.get().to_be_bytes()],
                &mut *master,
            )
            .expect("32-byte HKDF output");
        let hkdf = Hkdf::<Sha256>::new(Some(&mailbox), &*master);
        let derive = |label: &[u8]| {
            let mut key = Zeroizing::new([0; 32]);
            hkdf.expand(label, &mut *key).expect("32-byte HKDF output");
            key
        };
        MailboxKeys {
            mailbox,
            epoch,
            access: derive(b"seton/v1/access-key"),
            encryption: derive(b"seton/v1/content-encryption-key"),
            blob: derive(b"seton/v1/blob-id-key"),
        }
    }
}

pub struct MailboxKeys {
    mailbox: [u8; 16],
    epoch: NonZeroU32,
    access: Zeroizing<[u8; 32]>,
    encryption: Zeroizing<[u8; 32]>,
    blob: Zeroizing<[u8; 32]>,
}

/// Coordinates from the expected path. For blobs supply the digest from the note.
#[derive(Clone, Copy)]
pub enum Object<'a> {
    LogItem { device: [u8; 16], seq: NonZeroU64 },
    Snapshot(&'a str),
    Blob { plaintext_sha256: [u8; 32] },
    Ack([u8; 16]),
    Manifest,
}

impl Object<'_> {
    fn kind(self) -> u8 {
        match self {
            Self::LogItem { .. } => 1,
            Self::Snapshot(_) => 2,
            Self::Blob { .. } => 3,
            Self::Ack(_) => 4,
            Self::Manifest => 5,
        }
    }

    fn verify_blob(self, plaintext: &[u8]) -> Result<(), CryptoError> {
        if let Self::Blob { plaintext_sha256 } = self
            && Sha256::digest(plaintext)[..] != plaintext_sha256
        {
            return Err(CryptoError::BlobMismatch);
        }
        Ok(())
    }
}

impl MailboxKeys {
    pub(crate) fn epoch(&self) -> NonZeroU32 {
        self.epoch
    }
    pub(crate) fn mailbox_id(&self) -> String {
        format!("{:032x}", u128::from_be_bytes(self.mailbox))
    }
    /// Hex-encode for Seton Relay bearer authentication only.
    pub fn access_key(&self) -> &[u8; 32] {
        &self.access
    }

    /// Hex-encode these raw bytes for the blob path.
    pub fn blob_id(&self, plaintext_sha256: &[u8; 32]) -> [u8; 32] {
        let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(&*self.blob).expect("32-byte HMAC key");
        mac.update(plaintext_sha256);
        mac.finalize().into_bytes().into()
    }

    fn aad(&self, object: Object<'_>) -> Vec<u8> {
        let mut aad = b"STN1\x01".to_vec();
        aad.extend([object.kind(), 0, 0]);
        aad.extend(self.epoch.get().to_be_bytes());
        aad.extend(self.mailbox);
        match object {
            Object::LogItem { device, seq } => {
                aad.extend(device);
                aad.extend(seq.get().to_be_bytes());
            }
            Object::Snapshot(id) => aad.extend_from_slice(id.as_bytes()),
            Object::Blob { plaintext_sha256 } => aad.extend(self.blob_id(&plaintext_sha256)),
            Object::Ack(device) => aad.extend(device),
            Object::Manifest => aad.extend(b"manifest"),
        }
        aad
    }

    pub fn encrypt(&self, object: Object<'_>, plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
        object.verify_blob(plaintext)?;
        let mut nonce = [0; 24];
        getrandom::fill(&mut nonce).map_err(|_| CryptoError::Randomness)?;
        let aad = self.aad(object);
        let ciphertext = XChaCha20Poly1305::new((&*self.encryption).into())
            .encrypt(
                (&nonce).into(),
                Payload {
                    msg: plaintext,
                    aad: &aad,
                },
            )
            .map_err(|_| CryptoError::Encryption)?;
        Ok([&aad[..12], &nonce, &ciphertext].concat())
    }

    /// Use the locally persisted epoch floor and the expected object, never server-supplied coordinates.
    pub fn decrypt(
        &self,
        object: Object<'_>,
        envelope: &[u8],
        min_known_epoch: NonZeroU32,
    ) -> Result<Vec<u8>, CryptoError> {
        if envelope.len() < 5 || &envelope[..4] != b"STN1" {
            return Err(CryptoError::InvalidEnvelope);
        }
        if envelope[4] > 1 {
            return Err(CryptoError::UnsupportedEnvelopeVersion(envelope[4]));
        }
        if envelope.len() < 52 || envelope[4..8] != [1, object.kind(), 0, 0] {
            return Err(CryptoError::InvalidEnvelope);
        }
        if self.epoch < min_known_epoch || envelope[8..12] != self.epoch.get().to_be_bytes() {
            return Err(CryptoError::InvalidEpoch);
        }
        let plaintext = XChaCha20Poly1305::new((&*self.encryption).into())
            .decrypt(
                (&envelope[12..36]).into(),
                Payload {
                    msg: &envelope[36..],
                    aad: &self.aad(object),
                },
            )
            .map_err(|_| CryptoError::Authentication)?;
        object.verify_blob(&plaintext)?;
        Ok(plaintext)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    const EPOCH: NonZeroU32 = NonZeroU32::new(42).unwrap();
    const DEVICE: [u8; 16] = 0x550e8400e29b41d4a716446655440000_u128.to_be_bytes();
    const LOG: Object<'static> = Object::LogItem {
        device: DEVICE,
        seq: NonZeroU64::new(257).unwrap(),
    };

    fn keys() -> MailboxKeys {
        RootSecret::from_bytes(std::array::from_fn(|i| i as u8))
            .derive(std::array::from_fn(|i| i as u8), EPOCH)
    }

    // Independent Python hmac.digest SHA-256 and PyNaCl/libsodium vectors.
    #[test]
    fn v1_vectors() {
        let keys = keys();
        assert_eq!(
            hex::encode(keys.access_key()),
            "41789c093471ff5419e1fbb641da542048dfe018c9d480bbac164e11346771d7"
        );
        assert_eq!(
            hex::encode(&keys.encryption[..]),
            "450054bb06f848ba3dce9f622f43c925a4bf9dc2641941b1a472d5a16cec46e1"
        );
        assert_eq!(
            hex::encode(&keys.blob[..]),
            "58fc6fafac75bb15163bc56e5ce7c8a85ff4025922723a317dd33904f2d89b46"
        );
        let plaintext_sha256 = Sha256::digest(b"hello").into();
        assert_eq!(
            hex::encode(keys.blob_id(&plaintext_sha256)),
            "74b47391cdb00a117ca6b5e712765e5159802cad4add2a62730ba9bf3ad67621"
        );
        let wrong = RootSecret::from_bytes([0; 32]).derive(keys.mailbox, EPOCH);
        for (kind, object, tagged) in [
            (1, LOG, "c0fc82a0d1c950bc3f0a25a0d9609c5a388bb1a260"),
            (
                2,
                Object::Snapshot("00000042-1735689600000-a1b2c3d4"),
                "c0fc82a0d154dae166ec9bef563701032b4a22e6b1",
            ),
            (
                3,
                Object::Blob { plaintext_sha256 },
                "c0fc82a0d1115096fc33f8be3162dba3a6ae21a0bd",
            ),
            (
                4,
                Object::Ack(DEVICE),
                "c0fc82a0d1f596d232bc781b089f2f086056060f86",
            ),
            (
                5,
                Object::Manifest,
                "c0fc82a0d17f13d84673bd404975ae1da4eebaff60",
            ),
        ] {
            let mut envelope = b"STN1\x01".to_vec();
            envelope.extend([kind, 0, 0, 0, 0, 0, 42]);
            envelope.extend(0..24);
            envelope.extend(hex::decode(tagged).unwrap());
            assert_eq!(keys.decrypt(object, &envelope, EPOCH).unwrap(), b"hello");
            assert_eq!(
                wrong.decrypt(object, &envelope, EPOCH),
                Err(CryptoError::Authentication)
            );
            envelope[36] ^= 1;
            assert_eq!(
                keys.decrypt(object, &envelope, EPOCH),
                Err(CryptoError::Authentication)
            );
            let fresh = keys.encrypt(object, b"hello").unwrap();
            assert_eq!(fresh.len(), 57);
            assert_eq!(&fresh[..12], &envelope[..12]);
            assert_eq!(keys.decrypt(object, &fresh, EPOCH).unwrap(), b"hello");
        }
    }

    #[test]
    fn fresh_nonces_and_authenticated_coordinates() {
        let k = keys();
        let data = k.encrypt(LOG, b"hello").unwrap();
        assert_ne!(data[12..36], k.encrypt(LOG, b"hello").unwrap()[12..36]);
        for object in [
            Object::LogItem {
                device: DEVICE,
                seq: NonZeroU64::MIN,
            },
            Object::LogItem {
                device: [0; 16],
                seq: NonZeroU64::new(257).unwrap(),
            },
        ] {
            assert_eq!(
                k.decrypt(object, &data, EPOCH),
                Err(CryptoError::Authentication)
            );
        }
        let mut other = keys();
        other.mailbox[0] ^= 1; // Isolate mailbox AAD binding from key derivation.
        assert_eq!(
            other.decrypt(LOG, &data, EPOCH),
            Err(CryptoError::Authentication)
        );
        assert_eq!(
            k.decrypt(Object::Manifest, &data, EPOCH),
            Err(CryptoError::InvalidEnvelope)
        );
        assert_eq!(
            k.decrypt(LOG, &data, NonZeroU32::new(43).unwrap()),
            Err(CryptoError::InvalidEpoch)
        );
        for i in 0..data.len() {
            assert!(k.decrypt(LOG, &data[..i], EPOCH).is_err());
            let mut changed = data.clone();
            changed[i] ^= 1;
            assert!(k.decrypt(LOG, &changed, EPOCH).is_err());
        }
        let mut future = data;
        future[4] = 2;
        assert_eq!(
            k.decrypt(LOG, &future, EPOCH),
            Err(CryptoError::UnsupportedEnvelopeVersion(2))
        );
    }

    #[test]
    fn authenticated_blob_must_match_note_digest() {
        let k = keys();
        let object = Object::Blob {
            plaintext_sha256: [0; 32],
        };
        assert_eq!(k.encrypt(object, b"hello"), Err(CryptoError::BlobMismatch));
        let aad = k.aad(object);
        let nonce = [0; 24];
        let ciphertext = XChaCha20Poly1305::new((&*k.encryption).into())
            .encrypt(
                (&nonce).into(),
                Payload {
                    msg: b"hello",
                    aad: &aad,
                },
            )
            .unwrap();
        let data = [&aad[..12], &nonce, &ciphertext].concat();
        assert_eq!(
            k.decrypt(object, &data, EPOCH),
            Err(CryptoError::BlobMismatch)
        );
    }
}
