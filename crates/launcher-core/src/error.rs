use std::fmt;

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error("I/O hiba: {0}")]
    Io(#[from] std::io::Error),
    #[error("halozati hiba: {0}")]
    Http(String),
    #[error("JSON hiba: {0}")]
    Json(#[from] serde_json::Error),
    #[error("archiv hiba: {0}")]
    Archive(String),
    #[error("ervenytelen adat: {0}")]
    Invalid(String),
    #[error("{0}")]
    Other(String),
    #[error("megszakitva")]
    Cancelled,
}

impl Error {
    pub fn http(msg: impl fmt::Display) -> Self {
        Error::Http(msg.to_string())
    }
    pub fn other(msg: impl Into<String>) -> Self {
        Error::Other(msg.into())
    }
    pub fn invalid(msg: impl Into<String>) -> Self {
        Error::Invalid(msg.into())
    }
}

pub type Result<T> = std::result::Result<T, Error>;
