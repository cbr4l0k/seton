use std::future::Future;
use std::pin::Pin;

#[cfg(feature = "url-title-worker")]
pub use super::http::HttpUrlTitleFetcher;

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum UrlTitleFetchResult {
    Resolved(String),
    EmptyTitle,
    NonHtml,
    Failed(String),
}

pub type UrlTitleFetchFuture<'a> = Pin<Box<dyn Future<Output = UrlTitleFetchResult> + Send + 'a>>;

pub trait UrlTitleFetcher: Send + Sync {
    fn fetch<'a>(&'a self, url: &'a str) -> UrlTitleFetchFuture<'a>;
}
