//! Microsoft-fiók bejelentkezés a PojavLauncher-féle folyamattal:
//! MSA authorization code -> Xbox Live -> XSTS -> Minecraft token -> profil.
//!
//! A böngészős lépést (login.live.com WebView) a Kotlin héj végzi, az
//! onnan kapott `code`-ot cseréli tokénre ez a modul. A refresh tokenből
//! a teljes lánc újra lefut (a Minecraft access token 24 órán belül lejár).

use crate::error::{Error, Result};
use serde_json::{json, Value};
use std::time::{SystemTime, UNIX_EPOCH};

/// A PojavLauncher által használt Live SDK kliensazonosító.
pub const CLIENT_ID: &str = "00000000402b5328";
pub const SCOPE: &str = "service::user.auth.xboxlive.com::MBI_SSL";
pub const REDIRECT_URL: &str = "https://login.live.com/oauth20_desktop.srf";

/// A bejelentkezési oldal URL-je, amit a WebView betölt.
pub const AUTHORIZE_URL: &str = "https://login.live.com/oauth20_authorize.srf\
?client_id=00000000402b5328\
&response_type=code\
&scope=service%3A%3Auser.auth.xboxlive.com%3A%3AMBI_SSL\
&redirect_url=https%3A%2F%2Flogin.live.com%2Foauth20_desktop.srf";

/// Az OAuth-válaszban szereplő érvényességi idő előtti megújítási küszöb (mp).
const REFRESH_MARGIN_SECS: i64 = 300;

/// Token-végpontok. A tesztek saját (helyi) címekkel helyettesítik.
struct Endpoints {
    token: String,
    xbl: String,
    xsts: String,
    mc_login: String,
    mc_profile: String,
}

impl Endpoints {
    fn prod() -> Self {
        Self {
            token: "https://login.live.com/oauth20_token.srf".to_string(),
            xbl: "https://user.auth.xboxlive.com/user/authenticate".to_string(),
            xsts: "https://xsts.auth.xboxlive.com/xsts/authorize".to_string(),
            mc_login: "https://api.minecraftservices.com/authentication/login_with_xbox".to_string(),
            mc_profile: "https://api.minecraftservices.com/minecraft/profile".to_string(),
        }
    }
}

/// Egy sikeres Microsoft-bejelentkezés (vagy token-megújítás) eredménye.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MicrosoftProfile {
    /// A Minecraft-fiók neve (a profilban ez lesz a játékosnév).
    pub name: String,
    /// A Minecraft-fiók UUID-ja kötőjeles formában.
    pub uuid: String,
    /// Minecraft access token (a játék indításához).
    pub access_token: String,
    /// Microsoft refresh token (a következő megújításhoz).
    pub refresh_token: String,
    /// Xbox felhasználóazonosító (xuid) a `--xuid` argumentumhoz.
    pub xuid: String,
    /// A Minecraft access token lejárata Unix másodpercben.
    pub expires_at: i64,
}

/// Aktuális Unix idő másodpercben.
pub fn now_unix() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

/// Igaz, ha a token már lejárt, vagy 5 percen belül lejár.
pub fn needs_refresh(expires_at: i64, now: i64) -> bool {
    expires_at <= now + REFRESH_MARGIN_SECS
}

/// Az XSTS 401 válaszában szereplő `XErr` kód magyar magyarázata.
pub fn xsts_error_message(xerr: i64) -> String {
    match xerr {
        2148916233 => "A Microsoft-fiókhoz nincs Xbox-profil. Jelentkezz be egyszer a xbox.com oldalon, majd próbáld újra.".to_string(),
        2148916235 => "Az Xbox Live ebben a régióban nem érhető el.".to_string(),
        2148916236 | 2148916237 => "A fiókhoz felnőttkorú-ellenőrzés szükséges az Xbox Live-nál.".to_string(),
        2148916238 => "Gyermekfiók: a szülői engedély hiányzik az Xbox Live-hoz.".to_string(),
        _ => format!("Xbox Live hitelesítési hiba (XErr {xerr})."),
    }
}

/// UUID kötőjeles formázása (a Mojang 32 hex karaktert ad vissza).
pub fn format_uuid(raw: &str) -> String {
    let hex: String = raw.chars().filter(|c| c.is_ascii_hexdigit()).collect();
    if hex.len() == 32 {
        format!(
            "{}-{}-{}-{}-{}",
            &hex[0..8],
            &hex[8..12],
            &hex[12..16],
            &hex[16..20],
            &hex[20..32]
        )
    } else {
        raw.to_string()
    }
}

/// Bejelentkezés a WebView-ból kapott OAuth `code`-dal.
pub fn login(agent: &ureq::Agent, code: &str) -> Result<MicrosoftProfile> {
    login_with(agent, code, &Endpoints::prod())
}

/// A munkamenet megújítása a mentett refresh tokennel.
pub fn refresh(agent: &ureq::Agent, refresh_token: &str) -> Result<MicrosoftProfile> {
    refresh_with(agent, refresh_token, &Endpoints::prod())
}

fn login_with(agent: &ureq::Agent, code: &str, ep: &Endpoints) -> Result<MicrosoftProfile> {
    let code = code.trim();
    if code.is_empty() {
        return Err(Error::other("Hiányzik a Microsoft bejelentkezési kód."));
    }
    let form = [
        ("client_id", CLIENT_ID),
        ("code", code),
        ("grant_type", "authorization_code"),
        ("redirect_url", REDIRECT_URL),
        ("scope", SCOPE),
    ];
    let (msa_access, refresh_token) = msa_tokens(agent, &ep.token, &form)?;
    finish_chain(agent, ep, &msa_access, refresh_token)
}

fn refresh_with(agent: &ureq::Agent, refresh_token: &str, ep: &Endpoints) -> Result<MicrosoftProfile> {
    let refresh_token = refresh_token.trim();
    if refresh_token.is_empty() {
        return Err(Error::other("Hiányzik a Microsoft refresh token."));
    }
    let form = [
        ("client_id", CLIENT_ID),
        ("refresh_token", refresh_token),
        ("grant_type", "refresh_token"),
        ("redirect_url", REDIRECT_URL),
        ("scope", SCOPE),
    ];
    let (msa_access, new_refresh) = msa_tokens(agent, &ep.token, &form)?;
    let refresh_token = if new_refresh.is_empty() {
        refresh_token.to_string()
    } else {
        new_refresh
    };
    finish_chain(agent, ep, &msa_access, refresh_token)
}

fn msa_tokens(
    agent: &ureq::Agent,
    url: &str,
    form: &[(&str, &str)],
) -> Result<(String, String)> {
    let resp = agent
        .post(url)
        .header("Accept", "application/json")
        .send_form(form.iter().copied());
    let (status, v) = http_json(resp, url)?;
    if !(200..300).contains(&status) {
        let detail = v
            .get("error_description")
            .and_then(Value::as_str)
            .or_else(|| v.get("error").and_then(Value::as_str))
            .unwrap_or("");
        let msg = if detail.is_empty() {
            format!("A Microsoft bejelentkezés sikertelen (HTTP {status}).")
        } else {
            format!("A Microsoft bejelentkezés sikertelen (HTTP {status}): {detail}")
        };
        return Err(Error::other(msg));
    }
    let access = v
        .get("access_token")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| Error::other("A Microsoft-válasz nem tartalmaz access_token-t."))?
        .to_string();
    let refresh = v
        .get("refresh_token")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    Ok((access, refresh))
}

/// Az MSA access tokentől a Minecraft-profilig tartó lánc.
fn finish_chain(
    agent: &ureq::Agent,
    ep: &Endpoints,
    msa_access: &str,
    refresh_token: String,
) -> Result<MicrosoftProfile> {
    // 2) Xbox Live (XBL) token. A Pojav ugyanígy nyers MSA tokent küld RpsTicketként.
    let xbl_body = json!({
        "Properties": {
            "AuthMethod": "RPS",
            "SiteName": "user.auth.xboxlive.com",
            "RpsTicket": msa_access,
        },
        "RelyingParty": "http://auth.xboxlive.com",
        "TokenType": "JWT",
    });
    let resp = agent
        .post(&ep.xbl)
        .header("Accept", "application/json")
        .send_json(&xbl_body);
    let (status, v) = http_json(resp, &ep.xbl)?;
    if !(200..300).contains(&status) {
        return Err(Error::other(format!(
            "Xbox Live bejelentkezés sikertelen (HTTP {status}). Próbáld újra később."
        )));
    }
    let xbl_token = v
        .get("Token")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| Error::other("Az Xbox Live-válasz nem tartalmaz tokent."))?
        .to_string();

    // 3) XSTS token (a Minecraft szolgáltatáshoz).
    let xsts_body = json!({
        "Properties": {
            "SandboxId": "RETAIL",
            "UserTokens": [xbl_token],
        },
        "RelyingParty": "rp://api.minecraftservices.com/",
        "TokenType": "JWT",
    });
    let resp = agent
        .post(&ep.xsts)
        .header("Accept", "application/json")
        .send_json(&xsts_body);
    let (status, v) = http_json(resp, &ep.xsts)?;
    if status == 401 {
        let xerr = v.get("XErr").and_then(Value::as_i64).unwrap_or(-1);
        return Err(Error::other(xsts_error_message(xerr)));
    }
    if !(200..300).contains(&status) {
        return Err(Error::other(format!(
            "Xbox Live (XSTS) hitelesítés sikertelen (HTTP {status})."
        )));
    }
    let xui = v.pointer("/DisplayClaims/xui/0");
    let uhs = xui
        .and_then(|x| x.get("uhs"))
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| Error::other("Az XSTS-válasz nem tartalmaz felhasználóazonosítót."))?
        .to_string();
    let xuid = xui
        .and_then(|x| x.get("xid"))
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .unwrap_or_else(|| uhs.clone());
    let xsts_token = v
        .get("Token")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| Error::other("Az XSTS-válasz nem tartalmaz tokent."))?
        .to_string();

    // 4) Minecraft access token.
    let mc_body = json!({
        "identityToken": format!("XBL3.0 x={uhs};{xsts_token}"),
    });
    let resp = agent
        .post(&ep.mc_login)
        .header("Accept", "application/json")
        .send_json(&mc_body);
    let (status, v) = http_json(resp, &ep.mc_login)?;
    if !(200..300).contains(&status) {
        let detail = v
            .get("errorMessage")
            .and_then(Value::as_str)
            .or_else(|| v.get("error").and_then(Value::as_str))
            .unwrap_or("");
        let msg = if detail.is_empty() {
            format!("A Minecraft bejelentkezés sikertelen (HTTP {status}).")
        } else {
            format!("A Minecraft bejelentkezés sikertelen (HTTP {status}): {detail}")
        };
        return Err(Error::other(msg));
    }
    let mc_token = v
        .get("access_token")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| Error::other("A Minecraft-válasz nem tartalmaz access_token-t."))?
        .to_string();
    let ttl = v.get("expires_in").and_then(Value::as_i64).unwrap_or(86400);
    let ttl = if ttl > 0 { ttl } else { 86400 };

    // 5) Minecraft-profil (játékosnév és UUID).
    let resp = agent
        .get(&ep.mc_profile)
        .header("Authorization", &format!("Bearer {mc_token}"))
        .header("Accept", "application/json")
        .call();
    let (status, v) = http_json(resp, &ep.mc_profile)?;
    if status == 404 {
        return Err(Error::other(
            "Ehhez a Microsoft-fiókhoz nincs Minecraft-profil: a játék nincs megvásárolva ezen a fiókon.".to_string(),
        ));
    }
    if !(200..300).contains(&status) {
        return Err(Error::other(format!(
            "A Minecraft-profil lekérése sikertelen (HTTP {status})."
        )));
    }
    let name = v
        .get("name")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| Error::other("A Minecraft-profil nem tartalmaz játékosnevet."))?
        .to_string();
    let raw_uuid = v
        .get("id")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| Error::other("A Minecraft-profil nem tartalmaz UUID-t."))?;
    let uuid = format_uuid(raw_uuid);

    Ok(MicrosoftProfile {
        name,
        uuid,
        access_token: mc_token,
        refresh_token,
        xuid,
        expires_at: now_unix() + ttl,
    })
}

fn http_json(
    result: std::result::Result<ureq::http::Response<ureq::Body>, ureq::Error>,
    url: &str,
) -> Result<(u16, Value)> {
    let mut resp = result.map_err(|e| Error::http(format!("{url}: {e}")))?;
    let status = resp.status().as_u16();
    let text = resp.body_mut().read_to_string().unwrap_or_default();
    let value = serde_json::from_str(&text).unwrap_or(Value::Null);
    Ok((status, value))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use std::net::TcpListener;
    use std::sync::{Arc, Mutex};

    type RequestLog = Arc<Mutex<Vec<(String, String)>>>;

    /// Apró helyi HTTP-szerver: minden kérésre a handler adja a választ.
    fn spawn_mock(
        expected: usize,
        handler: impl Fn(&str, &str) -> (u16, String) + Send + 'static,
    ) -> (String, RequestLog, std::thread::JoinHandle<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let log: RequestLog = Arc::new(Mutex::new(Vec::new()));
        let log2 = Arc::clone(&log);
        let handle = std::thread::spawn(move || {
            for _ in 0..expected {
                let (mut stream, _) = listener.accept().unwrap();
                let mut buf: Vec<u8> = Vec::new();
                let mut tmp = [0u8; 4096];
                let header_end;
                loop {
                    let n = stream.read(&mut tmp).unwrap_or(0);
                    if n == 0 {
                        return;
                    }
                    buf.extend_from_slice(&tmp[..n]);
                    if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                        header_end = pos + 4;
                        break;
                    }
                }
                let headers = String::from_utf8_lossy(&buf[..header_end]).to_string();
                let content_length: usize = headers
                    .lines()
                    .find_map(|l| {
                        let lower = l.to_ascii_lowercase();
                        lower
                            .strip_prefix("content-length:")
                            .map(|v| v.trim().parse().unwrap_or(0))
                    })
                    .unwrap_or(0);
                while buf.len() < header_end + content_length {
                    let n = stream.read(&mut tmp).unwrap_or(0);
                    if n == 0 {
                        break;
                    }
                    buf.extend_from_slice(&tmp[..n]);
                }
                let body = String::from_utf8_lossy(&buf[header_end..]).to_string();
                let request_line = headers.lines().next().unwrap_or("").to_string();
                log2.lock().unwrap().push((request_line.clone(), body.clone()));
                let (status, resp_body) = handler(&request_line, &body);
                let resp = format!(
                    "HTTP/1.1 {status} OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                    resp_body.as_bytes().len(),
                    resp_body
                );
                let _ = stream.write_all(resp.as_bytes());
                let _ = stream.flush();
            }
        });
        (format!("http://{addr}"), log, handle)
    }

    fn endpoints(base: &str) -> Endpoints {
        Endpoints {
            token: format!("{base}/token"),
            xbl: format!("{base}/xbl"),
            xsts: format!("{base}/xsts"),
            mc_login: format!("{base}/mclogin"),
            mc_profile: format!("{base}/mcprofile"),
        }
    }

    fn path_of(request_line: &str) -> &str {
        request_line.split(' ').nth(1).unwrap_or("")
    }

    /// A JSON-törzsek közti szóközöket eltünteti (a ureq pretty JSON-t küld).
    fn compact_json(body: &str) -> String {
        body.chars().filter(|c| !c.is_whitespace()).collect()
    }

    #[test]
    fn formats_uuids_and_checks_expiry() {
        assert_eq!(
            format_uuid("069a79f444e94726a5befca90e38aaf5"),
            "069a79f4-44e9-4726-a5be-fca90e38aaf5"
        );
        assert_eq!(
            format_uuid("069a79f4-44e9-4726-a5be-fca90e38aaf5"),
            "069a79f4-44e9-4726-a5be-fca90e38aaf5"
        );
        assert_eq!(format_uuid("rovid"), "rovid");
        assert!(needs_refresh(1000, 800));
        assert!(needs_refresh(1299, 1000));
        assert!(!needs_refresh(1301, 1000));
        assert!(!needs_refresh(now_unix() + 3600, now_unix()));
        assert!(needs_refresh(0, now_unix()));
    }

    #[test]
    fn maps_xsts_errors_to_hungarian() {
        assert!(xsts_error_message(2148916233).contains("Xbox-profil"));
        assert!(xsts_error_message(2148916235).contains("régió"));
        assert!(xsts_error_message(2148916236).contains("felnőttkorú"));
        assert!(xsts_error_message(2148916237).contains("felnőttkorú"));
        assert!(xsts_error_message(2148916238).contains("Gyermekfiók"));
        assert!(xsts_error_message(42).contains("42"));
    }

    #[test]
    fn full_login_chain_against_mock_server() {
        let token_body = r#"{"access_token":"msa-access","refresh_token":"msa-refresh","expires_in":3600}"#;
        let xbl_body = r#"{"Token":"xbl-token"}"#;
        let xsts_body = r#"{"Token":"xsts-token","DisplayClaims":{"xui":[{"uhs":"uhs-1","xid":"2535000000000001"}]}}"#;
        let mc_body = r#"{"access_token":"mc-token","expires_in":86400}"#;
        let profile_body = r#"{"id":"069a79f444e94726a5befca90e38aaf5","name":"Steve"}"#;
        let (base, log, handle) = spawn_mock(5, move |line, body| match path_of(line) {
            "/token" => {
                assert!(body.contains("grant_type=authorization_code"), "{body}");
                assert!(body.contains("code=abc123"), "{body}");
                (200, token_body.to_string())
            }
            "/xbl" => {
                let compact = compact_json(body);
                assert!(compact.contains(r#""RpsTicket":"msa-access""#), "{body}");
                (200, xbl_body.to_string())
            }
            "/xsts" => {
                let compact = compact_json(body);
                assert!(compact.contains(r#""UserTokens":["xbl-token"]"#), "{body}");
                (200, xsts_body.to_string())
            }
            "/mclogin" => {
                let compact = compact_json(body);
                assert!(
                    // a compact_json a stringen belüli szóközt is törli, ezért itt "XBL3.0x=..."
                    compact.contains(r#""identityToken":"XBL3.0x=uhs-1;xsts-token""#),
                    "{body}"
                );
                (200, mc_body.to_string())
            }
            "/mcprofile" => (200, profile_body.to_string()),
            other => panic!("váratlan kérés: {other}"),
        });
        let agent = crate::net::agent().unwrap();
        let before = now_unix();
        let acc = login_with(&agent, "abc123", &endpoints(&base)).unwrap();
        handle.join().unwrap();
        assert_eq!(acc.name, "Steve");
        assert_eq!(acc.uuid, "069a79f4-44e9-4726-a5be-fca90e38aaf5");
        assert_eq!(acc.access_token, "mc-token");
        assert_eq!(acc.refresh_token, "msa-refresh");
        assert_eq!(acc.xuid, "2535000000000001");
        assert!(acc.expires_at >= before + 86400);
        let reqs = log.lock().unwrap();
        assert_eq!(reqs.len(), 5);
        assert!(reqs[0].1.contains("client_id=00000000402b5328"));
        assert!(reqs[4].0.starts_with("GET /mcprofile"));
        // A profil lekérése a Minecraft tokent Bearer fejlével küldi.
        assert!(reqs[4].1.is_empty());
    }

    #[test]
    fn refresh_uses_refresh_token_grant() {
        let token_body = r#"{"access_token":"msa-access-2","refresh_token":"msa-refresh-2"}"#;
        let (base, log, handle) = spawn_mock(5, move |line, body| match path_of(line) {
            "/token" => {
                assert!(body.contains("grant_type=refresh_token"), "{body}");
                assert!(body.contains("refresh_token=old-refresh"), "{body}");
                (200, token_body.to_string())
            }
            "/xbl" => (200, r#"{"Token":"xbl-2"}"#.to_string()),
            "/xsts" => (
                200,
                r#"{"Token":"xsts-2","DisplayClaims":{"xui":[{"uhs":"uhs-2"}]}}"#.to_string(),
            ),
            "/mclogin" => (200, r#"{"access_token":"mc-2","expires_in":3600}"#.to_string()),
            "/mcprofile" => (200, r#"{"id":"069a79f444e94726a5befca90e38aaf5","name":"Alex"}"#.to_string()),
            other => panic!("váratlan kérés: {other}"),
        });
        let agent = crate::net::agent().unwrap();
        let acc = refresh_with(&agent, "old-refresh", &endpoints(&base)).unwrap();
        handle.join().unwrap();
        assert_eq!(acc.name, "Alex");
        assert_eq!(acc.access_token, "mc-2");
        assert_eq!(acc.refresh_token, "msa-refresh-2");
        // Ha az XSTS nem ad xid-et, a uhs kerül xuid-ként.
        assert_eq!(acc.xuid, "uhs-2");
        assert_eq!(log.lock().unwrap().len(), 5);
    }

    #[test]
    fn xsts_401_surfaces_child_account_message() {
        let (base, _log, handle) = spawn_mock(3, |line, _body| match path_of(line) {
            "/token" => (
                200,
                r#"{"access_token":"msa","refresh_token":"r"}"#.to_string(),
            ),
            "/xbl" => (200, r#"{"Token":"xbl"}"#.to_string()),
            "/xsts" => (401, r#"{"XErr":2148916238}"#.to_string()),
            other => panic!("váratlan kérés: {other}"),
        });
        let agent = crate::net::agent().unwrap();
        let err = login_with(&agent, "code", &endpoints(&base)).unwrap_err();
        handle.join().unwrap();
        assert!(err.to_string().contains("Gyermekfiók"), "{err}");
    }

    #[test]
    fn missing_minecraft_profile_is_reported() {
        let (base, _log, handle) = spawn_mock(5, |line, _body| match path_of(line) {
            "/token" => (200, r#"{"access_token":"msa","refresh_token":"r"}"#.to_string()),
            "/xbl" => (200, r#"{"Token":"xbl"}"#.to_string()),
            "/xsts" => (
                200,
                r#"{"Token":"xsts","DisplayClaims":{"xui":[{"uhs":"u","xid":"x"}]}}"#.to_string(),
            ),
            "/mclogin" => (200, r#"{"access_token":"mc"}"#.to_string()),
            "/mcprofile" => (404, r#"{"error":"NOT_FOUND"}"#.to_string()),
            other => panic!("váratlan kérés: {other}"),
        });
        let agent = crate::net::agent().unwrap();
        let err = login_with(&agent, "code", &endpoints(&base)).unwrap_err();
        handle.join().unwrap();
        assert!(err.to_string().contains("nincs Minecraft-profil"), "{err}");
    }

    #[test]
    fn empty_code_and_refresh_token_are_rejected() {
        let agent = crate::net::agent().unwrap();
        assert!(login(&agent, "  ").is_err());
        assert!(refresh(&agent, "").is_err());
    }
}
