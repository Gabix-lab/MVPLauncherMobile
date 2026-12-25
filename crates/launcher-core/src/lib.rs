//! MVP Launcher mobil mag (platform-független Rust).
//!
//! A crate felelős a teljes launcher-logikáért:
//! - [`settings`]: beállítások (a desktop `settings.json`-nal kompatibilis)
//! - [`version`]: Mojang manifest, verzió JSON, szabályok, argumentumok
//! - [`fabric`]: Fabric meta (loader választás, profil JSON)
//! - [`net`]: HTTP kliens és streamelt letöltés SHA-1 ellenőrzéssel
//! - [`java`]: JRE 17 letöltése és kicsomagolása (Pojav archívumok)
//! - [`install`]: teljes telepítési folyamat
//! - [`launch`]: indítási terv (classpath, JVM- és játék-argumentumok)
//! - [`mods`]: modok listázása, ki-/bekapcsolása, törlése
//! - [`modrinth`]: Modrinth keresés és mod telepítés

pub mod error;
pub mod event;
pub mod fabric;
pub mod install;
pub mod java;
pub mod launch;
pub mod microsoft;
pub mod mods;
pub mod modrinth;
pub mod net;
pub mod paths;
pub mod settings;
pub mod version;

pub use error::{Error, Result};
pub use event::{Event, Reporter, SharedReporter};
pub use paths::Paths;
pub use settings::Settings;
