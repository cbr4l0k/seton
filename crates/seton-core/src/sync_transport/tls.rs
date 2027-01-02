//! Shared HTTPS enforcement, private home-server TLS trust, and HTTP helpers
//! used by both [`super::webdav::WebDavTransport`] and [`super::relay::RelayTransport`].
//!
//! Conforms to `docs/sync-mailbox-spec.md` §6.1 and §6.2.

use std::fmt;
use std::sync::Arc;
use std::time::Duration;

use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use reqwest::header::{ETAG, RETRY_AFTER};
use reqwest::{Client, StatusCode};
use rustls::client::WebPkiServerVerifier;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::WebPkiSupportedAlgorithms;
use rustls::pki_types::pem::PemObject;
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{ClientConfig, DigitallySignedStruct, RootCertStore, SignatureScheme};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use url::{Host, Url};

use super::{TransportError, TransportResult};

pub(crate) const DEFAULT_HTTP_TIMEOUT: Duration = Duration::from_secs(30);

/// Private home-server TLS trust configuration (spec §6.2).
///
/// Intentionally omits any "disable certificate verification" option.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct TlsTrustConfig {
    /// Optional PEM-encoded private root CA certificate(s) trusted for this endpoint.
    /// Full X.509 chain validation, expiration, and hostname/SAN verification remain enforced.
    pub custom_root_ca_pem: Option<Vec<u8>>,
    /// Optional 43-character Base64url (no padding) SHA-256 fingerprint of the server's
    /// Subject Public Key Info (SPKI), matching the `fp` parameter in pairing URIs.
    pub spki_sha256_pin_b64u: Option<String>,
}

/// Validate that `mailbox_id` is 32 lowercase hex characters.
pub(crate) fn validate_mailbox_id(mailbox_id: &str) -> TransportResult<()> {
    if mailbox_id.len() != 32
        || !mailbox_id
            .bytes()
            .all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
    {
        return Err(TransportError::InvalidArgument(format!(
            "mailbox_id must be 32 lowercase hex chars: {mailbox_id}"
        )));
    }
    Ok(())
}

/// Validate and normalize a user-configured sync server base URL.
///
/// Enforces `https://` by default, allows `http://` only for loopback hosts when
/// `allow_insecure_loopback_http` is true, and rejects embedded URL credentials.
pub(crate) fn validate_server_base_url(
    base_url: &str,
    allow_insecure_loopback_http: bool,
    transport_label: &str,
) -> TransportResult<Url> {
    let url = Url::parse(base_url.trim()).map_err(|err| {
        TransportError::InvalidArgument(format!("invalid {transport_label} base_url: {err}"))
    })?;

    if !url.username().is_empty() || url.password().is_some() {
        return Err(TransportError::InvalidArgument(format!(
            "{transport_label} credentials must not be embedded in base_url"
        )));
    }

    match url.scheme() {
        "https" => {}
        "http" => {
            if !allow_insecure_loopback_http || !is_loopback_host(&url) {
                return Err(TransportError::InvalidArgument(format!(
                    "{transport_label} transport requires https:// (plain http:// is only allowed for loopback testing)"
                )));
            }
        }
        other => {
            return Err(TransportError::InvalidArgument(format!(
                "unsupported {transport_label} URL scheme: {other}"
            )));
        }
    }

    if url.host().is_none() {
        return Err(TransportError::InvalidArgument(format!(
            "{transport_label} base_url must include a host"
        )));
    }

    Ok(url)
}

pub(crate) fn is_loopback_host(url: &Url) -> bool {
    match url.host() {
        Some(Host::Domain(domain)) => domain.eq_ignore_ascii_case("localhost"),
        Some(Host::Ipv4(ip)) => ip.is_loopback(),
        Some(Host::Ipv6(ip)) => ip.is_loopback(),
        None => false,
    }
}

pub(crate) fn build_http_client(
    tls: &TlsTrustConfig,
    timeout: Duration,
    transport_label: &str,
) -> TransportResult<Client> {
    let tls_config = build_tls_client_config(tls)?;
    Client::builder()
        .use_preconfigured_tls(tls_config)
        .redirect(reqwest::redirect::Policy::none())
        .timeout(timeout)
        .build()
        .map_err(|err| {
            TransportError::Backend(format!(
                "failed to build {transport_label} HTTP client: {err}"
            ))
        })
}

pub(crate) fn extract_etag(resp: &reqwest::Response) -> Option<String> {
    resp.headers()
        .get(ETAG)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

pub(crate) fn map_reqwest_error(err: reqwest::Error) -> TransportError {
    if err.is_timeout() {
        TransportError::Timeout(err.to_string())
    } else if err.is_connect() {
        TransportError::ConnectionDropped(err.to_string())
    } else {
        TransportError::Backend(err.to_string())
    }
}

pub(crate) fn map_status_error(
    status: StatusCode,
    resp: &reqwest::Response,
    context: String,
) -> TransportError {
    match status {
        StatusCode::UNAUTHORIZED | StatusCode::FORBIDDEN => {
            TransportError::Unauthorized(format!("{context}: HTTP {status}"))
        }
        StatusCode::NOT_FOUND => TransportError::NotFound(format!("{context}: HTTP 404")),
        StatusCode::CONFLICT => TransportError::Conflict(format!("{context}: HTTP 409")),
        StatusCode::PRECONDITION_FAILED => TransportError::PreconditionFailed {
            expected: None,
            actual: None,
        },
        StatusCode::PAYLOAD_TOO_LARGE => {
            TransportError::PayloadTooLarge(format!("{context}: HTTP 413"))
        }
        StatusCode::TOO_MANY_REQUESTS => {
            let retry_after_ms = resp
                .headers()
                .get(RETRY_AFTER)
                .and_then(|v| v.to_str().ok())
                .and_then(|s| s.trim().parse::<u64>().ok())
                .map(|secs| secs.saturating_mul(1000));
            TransportError::RateLimited { retry_after_ms }
        }
        _ => TransportError::Backend(format!("{context}: HTTP {status}")),
    }
}

/// Compute the SHA-256 hash of a DER-encoded X.509 certificate's Subject Public Key Info (SPKI).
pub fn spki_sha256_from_der(cert_der: &[u8]) -> TransportResult<[u8; 32]> {
    let spki = extract_spki_from_der(cert_der)?;
    Ok(Sha256::digest(spki).into())
}

/// Format a 32-byte SPKI SHA-256 digest as the 43-char Base64url (no padding) pin used in pairing URIs.
pub fn format_spki_pin_b64u(digest: &[u8; 32]) -> String {
    URL_SAFE_NO_PAD.encode(digest)
}

/// Parse a 43-char Base64url (no padding) SPKI SHA-256 fingerprint into its raw 32 bytes.
pub fn parse_spki_pin_b64u(pin: &str) -> TransportResult<[u8; 32]> {
    let trimmed = pin.trim();
    if trimmed.len() != 43 {
        return Err(TransportError::InvalidArgument(
            "SPKI SHA-256 pin must be 43 Base64url characters (no padding)".to_string(),
        ));
    }
    let decoded = URL_SAFE_NO_PAD.decode(trimmed).map_err(|err| {
        TransportError::InvalidArgument(format!("invalid Base64url SPKI pin: {err}"))
    })?;
    decoded.try_into().map_err(|_| {
        TransportError::InvalidArgument("SPKI SHA-256 pin must decode to 32 bytes".to_string())
    })
}

pub(crate) fn build_tls_client_config(tls: &TlsTrustConfig) -> TransportResult<ClientConfig> {
    #[allow(deprecated)]
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let supported_algs = provider.signature_verification_algorithms;

    let custom_root_store = if let Some(pem_bytes) = tls.custom_root_ca_pem.as_deref() {
        let mut store = RootCertStore::empty();
        let mut count = 0usize;
        for cert in CertificateDer::pem_slice_iter(pem_bytes) {
            let cert = cert.map_err(|err| {
                TransportError::InvalidArgument(format!("invalid custom root CA PEM: {err}"))
            })?;
            store.add(cert).map_err(|err| {
                TransportError::InvalidArgument(format!(
                    "failed to add custom root CA certificate: {err}"
                ))
            })?;
            count += 1;
        }
        if count == 0 {
            return Err(TransportError::InvalidArgument(
                "custom_root_ca_pem did not contain any PEM certificates".to_string(),
            ));
        }
        Some(Arc::new(store))
    } else {
        None
    };

    let expected_pin = tls
        .spki_sha256_pin_b64u
        .as_deref()
        .map(parse_spki_pin_b64u)
        .transpose()?;

    let builder = ClientConfig::builder_with_provider(Arc::clone(&provider))
        .with_protocol_versions(&[&rustls::version::TLS13, &rustls::version::TLS12])
        .map_err(|err| {
            TransportError::Backend(format!("failed to configure TLS versions: {err}"))
        })?;

    let config = match (custom_root_store, expected_pin) {
        (None, None) => {
            let mut store = RootCertStore::empty();
            store.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
            builder.with_root_certificates(store).with_no_client_auth()
        }
        (Some(store), None) => {
            let verifier =
                WebPkiServerVerifier::builder_with_provider(store, Arc::clone(&provider))
                    .build()
                    .map_err(|err| {
                        TransportError::Backend(format!(
                            "failed to build custom CA verifier: {err}"
                        ))
                    })?;
            builder
                .dangerous()
                .with_custom_certificate_verifier(verifier)
                .with_no_client_auth()
        }
        (maybe_store, Some(pin)) => {
            let chain_verifier: Option<Arc<dyn ServerCertVerifier>> = match maybe_store {
                Some(store) => {
                    let v =
                        WebPkiServerVerifier::builder_with_provider(store, Arc::clone(&provider))
                            .build()
                            .map_err(|err| {
                                TransportError::Backend(format!(
                                    "failed to build custom CA verifier: {err}"
                                ))
                            })?;
                    Some(v)
                }
                None => None,
            };
            let verifier = Arc::new(SpkiPinVerifier {
                expected_pin: pin,
                supported_algs,
                chain_verifier,
            });
            builder
                .dangerous()
                .with_custom_certificate_verifier(verifier)
                .with_no_client_auth()
        }
    };

    Ok(config)
}

#[derive(Debug)]
struct SpkiPinError(&'static str);

impl fmt::Display for SpkiPinError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.0)
    }
}

impl std::error::Error for SpkiPinError {}

#[derive(Debug)]
struct SpkiPinVerifier {
    expected_pin: [u8; 32],
    supported_algs: WebPkiSupportedAlgorithms,
    chain_verifier: Option<Arc<dyn ServerCertVerifier>>,
}

impl ServerCertVerifier for SpkiPinVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        intermediates: &[CertificateDer<'_>],
        server_name: &ServerName<'_>,
        ocsp_response: &[u8],
        now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        if let Some(chain_verifier) = &self.chain_verifier {
            chain_verifier.verify_server_cert(
                end_entity,
                intermediates,
                server_name,
                ocsp_response,
                now,
            )?;
        }

        let actual_pin = spki_sha256_from_der(end_entity.as_ref()).map_err(|_| {
            rustls::Error::InvalidCertificate(rustls::CertificateError::BadEncoding)
        })?;

        if actual_pin.as_slice().ct_eq(&self.expected_pin).into() {
            Ok(ServerCertVerified::assertion())
        } else {
            Err(rustls::Error::InvalidCertificate(
                rustls::CertificateError::Other(rustls::OtherError(Arc::new(SpkiPinError(
                    "server SPKI SHA-256 fingerprint does not match pinned value",
                )))),
            ))
        }
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls12_signature(message, cert, dss, &self.supported_algs)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls13_signature(message, cert, dss, &self.supported_algs)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.supported_algs.supported_schemes()
    }
}

/// Extract the raw DER TLV bytes of `subjectPublicKeyInfo` from a DER-encoded X.509 certificate.
fn extract_spki_from_der(cert_der: &[u8]) -> TransportResult<&[u8]> {
    let (cert_tag, cert_val, cert_rest) = parse_der_tlv(cert_der)?;
    if cert_tag != 0x30 || !cert_rest.is_empty() {
        return Err(TransportError::InvalidArgument(
            "invalid X.509 DER certificate outer SEQUENCE".to_string(),
        ));
    }

    let (tbs_tag, tbs_val, _) = parse_der_tlv(cert_val)?;
    if tbs_tag != 0x30 {
        return Err(TransportError::InvalidArgument(
            "invalid X.509 DER TBSCertificate SEQUENCE".to_string(),
        ));
    }

    let mut cursor = tbs_val;

    // Optional explicit [0] version tag.
    if cursor.first() == Some(&0xA0) {
        let (_, _, rest) = parse_der_tlv(cursor)?;
        cursor = rest;
    }

    // Skip: serialNumber, signature, issuer, validity, subject (5 fields).
    for _ in 0..5 {
        let (_, _, rest) = parse_der_tlv(cursor)?;
        cursor = rest;
    }

    // Next element is subjectPublicKeyInfo (SEQUENCE, tag 0x30).
    let (spki_tag, _, rest) = parse_der_tlv(cursor)?;
    if spki_tag != 0x30 {
        return Err(TransportError::InvalidArgument(
            "invalid X.509 DER SubjectPublicKeyInfo SEQUENCE".to_string(),
        ));
    }

    let spki_len = cursor.len() - rest.len();
    Ok(&cursor[..spki_len])
}

/// Parse one DER TLV element, returning `(tag, value_slice, remaining_slice)`.
fn parse_der_tlv(input: &[u8]) -> TransportResult<(u8, &[u8], &[u8])> {
    let (&tag, after_tag) = input.split_first().ok_or_else(|| {
        TransportError::InvalidArgument("unexpected EOF while reading DER tag".to_string())
    })?;
    let (&first_len, after_len_byte) = after_tag.split_first().ok_or_else(|| {
        TransportError::InvalidArgument("unexpected EOF while reading DER length".to_string())
    })?;

    let (len, value_and_rest) = if first_len & 0x80 == 0 {
        (usize::from(first_len), after_len_byte)
    } else {
        let num_octets = usize::from(first_len & 0x7F);
        if num_octets == 0 || num_octets > std::mem::size_of::<usize>() {
            return Err(TransportError::InvalidArgument(
                "unsupported DER length encoding".to_string(),
            ));
        }
        if after_len_byte.len() < num_octets {
            return Err(TransportError::InvalidArgument(
                "truncated DER length octets".to_string(),
            ));
        }
        let mut len = 0usize;
        for &b in &after_len_byte[..num_octets] {
            len = (len << 8) | usize::from(b);
        }
        (len, &after_len_byte[num_octets..])
    };

    if value_and_rest.len() < len {
        return Err(TransportError::InvalidArgument(
            "truncated DER element payload".to_string(),
        ));
    }

    Ok((tag, &value_and_rest[..len], &value_and_rest[len..]))
}
