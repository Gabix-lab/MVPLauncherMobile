use crate::error::{Error, Result};
use std::sync::atomic::{AtomicBool, Ordering};

/// Haladasi / naplo esemeny, amit a mag a hivo fele kuld.
#[derive(Debug, Clone)]
pub enum Event {
    Log(String),
    Stage {
        name: String,
        done: u64,
        total: u64,
        detail: String,
    },
}

/// A hivo altal atadott esemenygyujto + megszakitasi jelzo.
pub struct Reporter<'a> {
    emit: &'a mut (dyn FnMut(Event) + Send),
    cancel: Option<&'a AtomicBool>,
}

impl<'a> Reporter<'a> {
    pub fn new(emit: &'a mut (dyn FnMut(Event) + Send), cancel: Option<&'a AtomicBool>) -> Self {
        Self { emit, cancel }
    }

    pub fn log(&mut self, msg: impl Into<String>) {
        (self.emit)(Event::Log(msg.into()));
    }

    pub fn stage(&mut self, name: &str, done: u64, total: u64, detail: impl Into<String>) {
        (self.emit)(Event::Stage {
            name: name.to_string(),
            done,
            total,
            detail: detail.into(),
        });
    }

    pub fn cancelled(&self) -> bool {
        self.cancel
            .map(|c| c.load(Ordering::Relaxed))
            .unwrap_or(false)
    }

    /// A megszakítás-jelző nyers referenciája (ha a hívó adott ilyet).
    pub fn cancel_flag(&self) -> Option<&AtomicBool> {
        self.cancel
    }

    pub fn check(&self) -> Result<()> {
        if self.cancelled() {
            Err(Error::Cancelled)
        } else {
            Ok(())
        }
    }
}

/// Szamlalo a párhuzamos letoltesekhez: egy megosztott `Reporter` mutexben.
pub struct SharedReporter<'a, 'r> {
    pub inner: std::sync::Mutex<&'r mut Reporter<'a>>,
}

impl<'a, 'r> SharedReporter<'a, 'r> {
    pub fn new(rep: &'r mut Reporter<'a>) -> Self {
        Self {
            inner: std::sync::Mutex::new(rep),
        }
    }
}
