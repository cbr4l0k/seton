//! Pairing codes contain the root secret. Never log or persist the URI in settings.
use crate::{
    SyncError,
    sync_crypto::{MailboxKeys, RootSecret},
};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD as B64};
use std::{collections::BTreeMap, num::NonZeroU32};
use url::Url;
use zeroize::Zeroizing;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Backend {
    Relay,
    WebDav,
}

pub struct PairingPayload {
    pub backend: Backend,
    pub url: Url,
    pub mailbox_id: [u8; 16],
    pub secret: RootSecret,
    pub epoch: NonZeroU32,
    pub fingerprint: Option<[u8; 32]>,
}

fn invalid() -> SyncError {
    SyncError::Invalid("invalid pairing code")
}

impl PairingPayload {
    pub fn keys(&self) -> MailboxKeys {
        self.secret.derive(self.mailbox_id, self.epoch)
    }
    fn validate(&self) -> Result<(), SyncError> {
        let u = &self.url;
        if u.scheme() != "https"
            || !u.has_host()
            || !u.username().is_empty()
            || u.password().is_some()
            || u.query().is_some()
            || u.fragment().is_some()
        {
            return Err(invalid());
        }
        Ok(())
    }
    pub fn encode(&self) -> Result<Zeroizing<String>, SyncError> {
        self.validate()?;
        let mut uri = Url::parse("seton-sync://v1").unwrap();
        uri.query_pairs_mut()
            .append_pair(
                "b",
                match self.backend {
                    Backend::Relay => "relay",
                    Backend::WebDav => "webdav",
                },
            )
            .append_pair("u", self.url.as_str())
            .append_pair("m", &hex::encode(self.mailbox_id))
            .append_pair("s", &Zeroizing::new(B64.encode(self.secret.as_bytes())))
            .append_pair("e", &self.epoch.to_string());
        if let Some(fp) = self.fingerprint {
            uri.query_pairs_mut().append_pair("fp", &B64.encode(fp));
        }
        Ok(Zeroizing::new(uri.into()))
    }
    pub fn decode(code: &str) -> Result<Self, SyncError> {
        let query = code.strip_prefix("seton-sync://v1?").ok_or_else(invalid)?;
        let mut fields = BTreeMap::new();
        for (k, v) in url::form_urlencoded::parse(query.as_bytes()) {
            if fields.insert(k, Zeroizing::new(v.into_owned())).is_some() {
                return Err(invalid());
            }
        }
        let get = |key: &str| fields.get(key).map(|s| s.as_str()).ok_or_else(invalid);
        let bytes = |s: &str| {
            let mut out = Zeroizing::new([0; 32]);
            if s.len() != 43 || B64.decode_slice(s, &mut *out).map_err(|_| invalid())? != 32 {
                return Err(invalid());
            }
            Ok(*out)
        };
        let mut mailbox_id = [0; 16];
        let m = get("m")?;
        hex::decode_to_slice(m, &mut mailbox_id).map_err(|_| invalid())?;
        if hex::encode(mailbox_id) != m
            || fields.len() != 5 + usize::from(fields.contains_key("fp"))
        {
            return Err(invalid());
        }
        let result = Self {
            backend: match get("b")? {
                "relay" => Backend::Relay,
                "webdav" => Backend::WebDav,
                _ => return Err(invalid()),
            },
            url: Url::parse(get("u")?).map_err(|_| invalid())?,
            mailbox_id,
            secret: RootSecret::from_bytes(bytes(get("s")?)?),
            epoch: get("e")?.parse().map_err(|_| invalid())?,
            fingerprint: fields.get("fp").map(|v| bytes(v)).transpose()?,
        };
        result.validate()?;
        Ok(result)
    }
}
