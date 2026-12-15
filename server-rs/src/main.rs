use std::{
    collections::BTreeMap,
    net::SocketAddr,
    path::{Path as FsPath, PathBuf},
    sync::{Arc, Mutex},
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use axum::{
    body::Bytes,
    extract::{DefaultBodyLimit, FromRequest, Path, RawQuery, Request, State},
    http::{header::CONTENT_TYPE, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Router,
};
use nextjson::{json, NsonDeserialize, NsonSerialize, Value};
use rand::RngExt;
use uuid::Uuid;

const MAX_DEVICES: usize = 8;
const MAX_ENVELOPES: usize = 8192;
const MAX_ENVELOPE_BYTES: usize = 4096;
const PAIRING_TTL_SECS: i64 = 600;

struct Json<T>(T);

impl<S, T> FromRequest<S> for Json<T>
where
    S: Send + Sync,
    T: for<'de> NsonDeserialize<'de>,
{
    type Rejection = Response;

    async fn from_request(request: Request, state: &S) -> Result<Self, Self::Rejection> {
        let content_type = request
            .headers()
            .get(CONTENT_TYPE)
            .and_then(|value| value.to_str().ok())
            .and_then(|value| value.parse::<mime::Mime>().ok());
        if !content_type.is_some_and(|kind| {
            kind.type_() == mime::APPLICATION
                && (kind.subtype() == mime::JSON || kind.suffix() == Some(mime::JSON))
        }) {
            return Err((
                StatusCode::UNSUPPORTED_MEDIA_TYPE,
                "Expected JSON content type",
            )
                .into_response());
        }
        let bytes = Bytes::from_request(request, state)
            .await
            .map_err(IntoResponse::into_response)?;
        nextjson::from_slice(&bytes).map(Self).map_err(|_| {
            if nextjson::from_slice::<Value>(&bytes).is_ok() {
                (StatusCode::UNPROCESSABLE_ENTITY, "Invalid JSON fields").into_response()
            } else {
                (StatusCode::BAD_REQUEST, "Malformed JSON").into_response()
            }
        })
    }
}

impl<T: NsonSerialize> IntoResponse for Json<T> {
    fn into_response(self) -> Response {
        match nextjson::to_vec(&self.0) {
            Ok(bytes) => ([(CONTENT_TYPE, "application/json")], bytes).into_response(),
            Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
        }
    }
}

#[derive(NsonSerialize, NsonDeserialize, Default)]
struct Store {
    spaces: BTreeMap<String, Space>,
    tokens: BTreeMap<String, TokenRef>,
    pairings: BTreeMap<String, Pairing>,
}

#[derive(NsonSerialize, NsonDeserialize)]
struct Space {
    id: String,
    created_at: i64,
    devices: Vec<Device>,
    envelopes: Vec<Envelope>,
    next_envelope: u64,
}

#[derive(NsonSerialize, NsonDeserialize, Clone)]
struct Device {
    id: String,
    name: String,
    public_key: String,
    created_at: i64,
    last_seen: i64,
}

#[derive(NsonSerialize, NsonDeserialize, Clone)]
struct Envelope {
    id: u64,
    from: String,
    to: Option<String>,
    ephemeral_public_key: String,
    nonce: String,
    ciphertext: String,
    message_id: String,
    created_at: i64,
}

#[derive(NsonSerialize, NsonDeserialize, Clone)]
struct TokenRef {
    space_id: String,
    device_id: String,
}

#[derive(NsonSerialize, NsonDeserialize, Clone)]
struct Pairing {
    space_id: String,
    expires_at: i64,
}

#[derive(Clone)]
struct AppState {
    store: Arc<Mutex<Store>>,
    data: Arc<PathBuf>,
}

struct ApiError(StatusCode, String);

impl ApiError {
    fn bad(message: impl Into<String>) -> Self {
        Self(StatusCode::BAD_REQUEST, message.into())
    }
    fn unauthorized() -> Self {
        Self(StatusCode::UNAUTHORIZED, "Invalid device token".into())
    }
    fn not_found(message: impl Into<String>) -> Self {
        Self(StatusCode::NOT_FOUND, message.into())
    }
    fn conflict(message: impl Into<String>) -> Self {
        Self(StatusCode::CONFLICT, message.into())
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        (self.0, Json(json!({ "error": self.1 }))).into_response()
    }
}

impl Store {
    fn load(path: &FsPath) -> Self {
        match std::fs::read(path) {
            Ok(bytes) => nextjson::from_slice(&bytes).unwrap_or_else(|error| {
                eprintln!("Data file is corrupt ({error}); backed up and restarted");
                let _ = std::fs::rename(path, path.with_extension("bak"));
                Store::default()
            }),
            Err(_) => Store::default(),
        }
    }

    fn save(&self, path: &FsPath) {
        let temp = path.with_extension("tmp");
        match nextjson::to_vec(self) {
            Ok(bytes) => {
                if std::fs::write(&temp, bytes).is_ok() {
                    let _ = std::fs::rename(&temp, path);
                }
            }
            Err(error) => eprintln!("Unable to serialize data: {error}"),
        }
    }

    fn prune_pairings(&mut self, now: i64) {
        self.pairings.retain(|_, pairing| pairing.expires_at > now);
    }
}

#[derive(NsonDeserialize)]
#[njson(rename_all = "camelCase")]
struct CreateSpaceRequest {
    name: String,
    public_key: String,
}

#[derive(NsonDeserialize)]
#[njson(rename_all = "camelCase")]
struct JoinRequest {
    pairing_code: String,
    name: String,
    public_key: String,
}

#[derive(NsonDeserialize)]
struct PairingRequest {
    #[njson(default)]
    rotate: bool,
}

#[derive(NsonDeserialize)]
#[njson(rename_all = "camelCase")]
struct EnvelopeRequest {
    to: Option<String>,
    ephemeral_public_key: String,
    nonce: String,
    ciphertext: String,
    #[njson(default)]
    message_id: String,
}

fn parse_pull_query(raw: Option<String>) -> (u64, u64) {
    let mut after = 0;
    let mut wait = 0;
    if let Some(raw) = raw {
        for pair in raw.split('&') {
            let Some((key, value)) = pair.split_once('=') else {
                continue;
            };
            match key {
                "after" => after = value.parse().unwrap_or(0),
                "wait" => wait = value.parse().unwrap_or(0),
                _ => {}
            }
        }
    }
    (after, wait)
}

#[derive(NsonSerialize)]
struct DeviceView {
    id: String,
    name: String,
    #[njson(rename = "publicKey")]
    public_key: String,
    created_at: i64,
    last_seen: i64,
}

#[derive(NsonSerialize)]
struct SpaceView {
    #[njson(rename = "spaceId")]
    space_id: String,
    #[njson(rename = "deviceId")]
    device_id: String,
    devices: Vec<DeviceView>,
    #[njson(rename = "serverTime")]
    server_time: i64,
}

#[derive(NsonSerialize)]
struct AuthView {
    #[njson(rename = "spaceId")]
    space_id: String,
    #[njson(rename = "deviceId")]
    device_id: String,
    token: String,
    #[njson(rename = "pairingCode")]
    pairing_code: String,
    devices: Vec<DeviceView>,
    #[njson(rename = "serverTime")]
    server_time: i64,
}

#[derive(NsonSerialize)]
struct EnvelopeView {
    id: u64,
    from: String,
    to: Option<String>,
    #[njson(rename = "ephemeralPublicKey")]
    ephemeral_public_key: String,
    nonce: String,
    ciphertext: String,
    #[njson(rename = "messageId")]
    message_id: String,
    #[njson(rename = "createdAt")]
    created_at: i64,
}

#[derive(NsonSerialize)]
struct PullView {
    envelopes: Vec<EnvelopeView>,
    cursor: u64,
    #[njson(rename = "serverTime")]
    server_time: i64,
}

fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|value| value.as_secs() as i64)
        .unwrap_or(0)
}

fn new_token() -> String {
    Uuid::new_v4().simple().to_string()
}

fn new_pairing_code() -> String {
    const ALPHABET: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    let mut rng = rand::rng();
    (0..8)
        .map(|_| ALPHABET[rng.random_range(0..ALPHABET.len())] as char)
        .collect()
}

fn clean_name(value: &str) -> String {
    let trimmed = value.trim();
    if trimmed.is_empty() {
        "Unnamed device".into()
    } else {
        trimmed.chars().take(40).collect()
    }
}

fn validate_public_key(value: &str) -> Result<(), ApiError> {
    if value.len() < 32 || value.len() > 256 {
        return Err(ApiError::bad("Invalid public key format"));
    }
    Ok(())
}

fn validate_envelope(body: &EnvelopeRequest) -> Result<(), ApiError> {
    for (label, value) in [
        ("ephemeral_public_key", body.ephemeral_public_key.as_str()),
        ("nonce", body.nonce.as_str()),
        ("ciphertext", body.ciphertext.as_str()),
    ] {
        if value.is_empty() || value.len() > MAX_ENVELOPE_BYTES {
            return Err(ApiError::bad(format!("{label} is empty or too long")));
        }
        if !value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_' || b == b'=')
        {
            return Err(ApiError::bad(format!("{label} is not valid base64url")));
        }
    }
    if body.ciphertext.len() < 24 {
        return Err(ApiError::bad("Ciphertext is too short"));
    }
    Ok(())
}

fn bearer(headers: &HeaderMap) -> Option<&str> {
    headers
        .get(axum::http::header::AUTHORIZATION)?
        .to_str()
        .ok()?
        .strip_prefix("Bearer ")
        .map(str::trim)
}

fn authenticate(state: &AppState, headers: &HeaderMap) -> Result<TokenRef, ApiError> {
    let token = bearer(headers).ok_or_else(ApiError::unauthorized)?;
    let store = state.store.lock().unwrap();
    store
        .tokens
        .get(token)
        .cloned()
        .ok_or_else(ApiError::unauthorized)
}

fn devices_view(space: &Space) -> Vec<DeviceView> {
    space
        .devices
        .iter()
        .map(|device| DeviceView {
            id: device.id.clone(),
            name: device.name.clone(),
            public_key: device.public_key.clone(),
            created_at: device.created_at,
            last_seen: device.last_seen,
        })
        .collect()
}

fn router(state: AppState) -> Router {
    Router::new()
        .route("/v1/health", get(health))
        .route("/v1/spaces", post(create_space))
        .route("/v1/spaces/join", post(join_space))
        .route("/v1/space", get(space_info))
        .route("/v1/pairing-code", post(pairing_code))
        .route("/v1/envelopes", post(push_envelope).get(pull_envelopes))
        .route("/v1/devices/{id}/revoke", post(revoke_device))
        .layer(DefaultBodyLimit::max(64 * 1024))
        .with_state(state)
}

async fn health(State(state): State<AppState>) -> Json<Value> {
    let store = state.store.lock().unwrap();
    let devices: usize = store.spaces.values().map(|space| space.devices.len()).sum();
    let envelopes: usize = store
        .spaces
        .values()
        .map(|space| space.envelopes.len())
        .sum();
    Json(json!({
        "ok": true,
        "spaces": store.spaces.len(),
        "devices": devices,
        "envelopes": envelopes,
        "serverTime": now(),
        "protocol": 1
    }))
}

async fn create_space(
    State(state): State<AppState>,
    Json(body): Json<CreateSpaceRequest>,
) -> Result<Json<AuthView>, ApiError> {
    validate_public_key(&body.public_key)?;
    let timestamp = now();
    let space_id = Uuid::new_v4().simple().to_string();
    let device = Device {
        id: Uuid::new_v4().simple().to_string(),
        name: clean_name(&body.name),
        public_key: body.public_key,
        created_at: timestamp,
        last_seen: timestamp,
    };
    let token = new_token();
    let pairing = new_pairing_code();
    let space = Space {
        id: space_id.clone(),
        created_at: timestamp,
        devices: vec![device.clone()],
        envelopes: Vec::new(),
        next_envelope: 1,
    };
    {
        let mut store = state.store.lock().unwrap();
        store.prune_pairings(timestamp);
        store.spaces.insert(space_id.clone(), space);
        store.tokens.insert(
            token.clone(),
            TokenRef {
                space_id: space_id.clone(),
                device_id: device.id.clone(),
            },
        );
        store.pairings.insert(
            pairing.clone(),
            Pairing {
                space_id: space_id.clone(),
                expires_at: timestamp + PAIRING_TTL_SECS,
            },
        );
        store.save(&state.data);
    }
    Ok(Json(AuthView {
        space_id,
        device_id: device.id.clone(),
        token,
        pairing_code: pairing,
        devices: devices_view(&Space {
            id: String::new(),
            created_at: 0,
            devices: vec![device],
            envelopes: Vec::new(),
            next_envelope: 0,
        }),
        server_time: timestamp,
    }))
}

async fn join_space(
    State(state): State<AppState>,
    Json(body): Json<JoinRequest>,
) -> Result<Json<AuthView>, ApiError> {
    validate_public_key(&body.public_key)?;
    let timestamp = now();
    let code = body
        .pairing_code
        .trim()
        .to_uppercase()
        .replace([' ', '-'], "");
    let token = new_token();
    let mut store = state.store.lock().unwrap();
    store.prune_pairings(timestamp);
    let pairing = store
        .pairings
        .get(&code)
        .cloned()
        .ok_or_else(|| ApiError::not_found("Pairing code is missing or expired"))?;
    let space = store
        .spaces
        .get_mut(&pairing.space_id)
        .ok_or_else(|| ApiError::not_found("Device space does not exist"))?;
    if space.devices.len() >= MAX_DEVICES {
        return Err(ApiError::conflict("Device limit reached"));
    }
    let device = Device {
        id: Uuid::new_v4().simple().to_string(),
        name: clean_name(&body.name),
        public_key: body.public_key,
        created_at: timestamp,
        last_seen: timestamp,
    };
    space.devices.push(device.clone());
    let space_id = space.id.clone();
    let devices = devices_view(space);
    store.tokens.insert(
        token.clone(),
        TokenRef {
            space_id: space_id.clone(),
            device_id: device.id.clone(),
        },
    );
    store.pairings.remove(&code);
    store.save(&state.data);
    Ok(Json(AuthView {
        space_id,
        device_id: device.id,
        token,
        pairing_code: String::new(),
        devices,
        server_time: timestamp,
    }))
}

async fn space_info(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> Result<Json<SpaceView>, ApiError> {
    let auth = authenticate(&state, &headers)?;
    let mut store = state.store.lock().unwrap();
    let timestamp = now();
    let space = store
        .spaces
        .get_mut(&auth.space_id)
        .ok_or_else(|| ApiError::not_found("Device space does not exist"))?;
    if let Some(device) = space.devices.iter_mut().find(|item| item.id == auth.device_id) {
        device.last_seen = timestamp;
    }
    let devices = devices_view(space);
    let space_id = space.id.clone();
    store.save(&state.data);
    Ok(Json(SpaceView {
        space_id,
        device_id: auth.device_id,
        devices,
        server_time: timestamp,
    }))
}

async fn pairing_code(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<PairingRequest>,
) -> Result<Json<Value>, ApiError> {
    let auth = authenticate(&state, &headers)?;
    let timestamp = now();
    let mut store = state.store.lock().unwrap();
    store.prune_pairings(timestamp);
    store
        .pairings
        .retain(|_, pairing| pairing.space_id != auth.space_id);
    let code = new_pairing_code();
    store.pairings.insert(
        code.clone(),
        Pairing {
            space_id: auth.space_id.clone(),
            expires_at: timestamp + PAIRING_TTL_SECS,
        },
    );
    store.save(&state.data);
    let _ = body.rotate;
    Ok(Json(json!({
        "pairingCode": code,
        "expiresAt": timestamp + PAIRING_TTL_SECS,
        "serverTime": timestamp
    })))
}

async fn push_envelope(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<EnvelopeRequest>,
) -> Result<Json<Value>, ApiError> {
    let auth = authenticate(&state, &headers)?;
    validate_envelope(&body)?;
    let timestamp = now();
    let mut store = state.store.lock().unwrap();
    let space = store
        .spaces
        .get_mut(&auth.space_id)
        .ok_or_else(|| ApiError::not_found("Device space does not exist"))?;
    if let Some(target) = body.to.as_deref() {
        if !space.devices.iter().any(|device| device.id == target) {
            return Err(ApiError::bad("Target device does not belong to this space"));
        }
    }
    let id = space.next_envelope;
    space.next_envelope += 1;
    space.envelopes.push(Envelope {
        id,
        from: auth.device_id.clone(),
        to: body.to,
        ephemeral_public_key: body.ephemeral_public_key,
        nonce: body.nonce,
        ciphertext: body.ciphertext,
        message_id: body.message_id.chars().take(80).collect(),
        created_at: timestamp,
    });
    while space.envelopes.len() > MAX_ENVELOPES {
        space.envelopes.remove(0);
    }
    store.save(&state.data);
    Ok(Json(
        json!({ "id": id, "cursor": id, "serverTime": timestamp }),
    ))
}

fn poll_envelopes(
    state: &AppState,
    auth: &TokenRef,
    after: u64,
) -> Result<(Vec<EnvelopeView>, u64, i64), ApiError> {
    let timestamp = now();
    let mut store = state.store.lock().unwrap();
    let space = store
        .spaces
        .get_mut(&auth.space_id)
        .ok_or_else(|| ApiError::not_found("Device space does not exist"))?;
    if let Some(device) = space.devices.iter_mut().find(|item| item.id == auth.device_id) {
        device.last_seen = timestamp;
    }
    let mut envelopes: Vec<EnvelopeView> = space
        .envelopes
        .iter()
        .filter(|envelope| {
            envelope.id > after
                && envelope.from != auth.device_id
                && envelope
                    .to
                    .as_deref()
                    .map(|target| target == auth.device_id)
                    .unwrap_or(true)
        })
        .take(200)
        .map(|envelope| EnvelopeView {
            id: envelope.id,
            from: envelope.from.clone(),
            to: envelope.to.clone(),
            ephemeral_public_key: envelope.ephemeral_public_key.clone(),
            nonce: envelope.nonce.clone(),
            ciphertext: envelope.ciphertext.clone(),
            message_id: envelope.message_id.clone(),
            created_at: envelope.created_at,
        })
        .collect();
    envelopes.sort_by_key(|envelope| envelope.id);
    let cursor = envelopes.last().map(|envelope| envelope.id).unwrap_or(after);
    if !envelopes.is_empty() {
        store.save(&state.data);
    }
    Ok((envelopes, cursor, timestamp))
}

async fn pull_envelopes(
    State(state): State<AppState>,
    headers: HeaderMap,
    RawQuery(raw): RawQuery,
) -> Result<Json<PullView>, ApiError> {
    let auth = authenticate(&state, &headers)?;
    let (after, wait) = parse_pull_query(raw);
    let wait = wait.min(30);
    let deadline = now() + wait as i64;
    loop {
        let (envelopes, cursor, timestamp) = poll_envelopes(&state, &auth, after)?;
        if !envelopes.is_empty() || timestamp >= deadline || wait == 0 {
            return Ok(Json(PullView {
                envelopes,
                cursor,
                server_time: timestamp,
            }));
        }
        tokio::time::sleep(Duration::from_millis(400)).await;
    }
}

async fn revoke_device(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<String>,
) -> Result<Json<Value>, ApiError> {
    let auth = authenticate(&state, &headers)?;
    if id == auth.device_id {
        return Err(ApiError::bad("Cannot revoke the current device"));
    }
    let mut store = state.store.lock().unwrap();
    let space = store
        .spaces
        .get_mut(&auth.space_id)
        .ok_or_else(|| ApiError::not_found("Device space does not exist"))?;
    space.devices.retain(|device| device.id != id);
    store
        .tokens
        .retain(|_, token| !(token.space_id == auth.space_id && token.device_id == id));
    store.save(&state.data);
    Ok(Json(json!({ "revoked": id, "serverTime": now() })))
}

fn parse_args() -> (SocketAddr, PathBuf) {
    let mut bind = "127.0.0.1:8787".to_string();
    let mut data = PathBuf::from("qingniao-sync-data.json");
    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--bind" => {
                if let Some(value) = args.next() {
                    bind = value;
                }
            }
            "--data" => {
                if let Some(value) = args.next() {
                    data = PathBuf::from(value);
                }
            }
            "--help" | "-h" => {
                println!(
                    "Qingniao sync service\n\nUsage:\n  qingniao-sync [--bind 127.0.0.1:8787] [--data ./data.json]\n\n\
                     The server stores encrypted envelopes. Deploy behind a TLS reverse proxy."
                );
                std::process::exit(0);
            }
            _ => {}
        }
    }
    let address = bind.parse().unwrap_or_else(|_| {
        eprintln!("Invalid listening address: {bind}");
        std::process::exit(2);
    });
    (address, data)
}

#[tokio::main]
async fn main() {
    let (address, data_path) = parse_args();
    if let Some(parent) = data_path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let store = Store::load(&data_path);
    let state = AppState {
        store: Arc::new(Mutex::new(store)),
        data: Arc::new(data_path.clone()),
    };
    let app = router(state);
    let listener = match tokio::net::TcpListener::bind(address).await {
        Ok(listener) => listener,
        Err(error) => {
            eprintln!("Unable to listen on {address}: {error}");
            std::process::exit(1);
        }
    };
    println!("Qingniao sync service started: http://{address}");
    println!("Data file: {}", data_path.display());
    println!("Only encrypted envelopes are stored. Use a TLS reverse proxy.");
    if let Err(error) = axum::serve(listener, app)
        .with_graceful_shutdown(async {
            let _ = tokio::signal::ctrl_c().await;
        })
        .await
    {
        eprintln!("Service terminated unexpectedly: {error}");
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_state() -> AppState {
        let path = std::env::temp_dir().join(format!("qingniao-sync-{}.json", Uuid::new_v4()));
        AppState {
            store: Arc::new(Mutex::new(Store::default())),
            data: Arc::new(path),
        }
    }

    #[test]
    fn pairing_codes_are_unambiguous_and_unique_enough() {
        let codes: Vec<String> = (0..64).map(|_| new_pairing_code()).collect();
        assert!(codes.iter().all(|code| code.len() == 8));
        assert!(codes
            .iter()
            .all(|code| !code.contains('0') && !code.contains('O') && !code.contains('I')));
        let unique: std::collections::HashSet<_> = codes.iter().collect();
        assert!(unique.len() > 60);
    }

    #[test]
    fn store_round_trip_survives_corruption() {
        let path = std::env::temp_dir().join(format!("qingniao-store-{}.json", Uuid::new_v4()));
        let mut store = Store::default();
        store.spaces.insert(
            "space".into(),
            Space {
                id: "space".into(),
                created_at: now(),
                devices: vec![Device {
                    id: "dev".into(),
                    name: "Test device".into(),
                    public_key: "pk".into(),
                    created_at: now(),
                    last_seen: now(),
                }],
                envelopes: Vec::new(),
                next_envelope: 1,
            },
        );
        store.save(&path);
        let loaded = Store::load(&path);
        assert_eq!(loaded.spaces["space"].devices.len(), 1);
        std::fs::write(&path, b"not-json").unwrap();
        let recovered = Store::load(&path);
        assert!(recovered.spaces.is_empty());
        assert!(path.with_extension("bak").exists());
        let _ = std::fs::remove_file(&path);
    }

    #[test]
    fn envelope_validation_rejects_plaintext_and_oversize() {
        let ok = EnvelopeRequest {
            to: None,
            ephemeral_public_key: "AAAA".into(),
            nonce: "BBBB".into(),
            ciphertext: "C".repeat(64),
            message_id: "m1".into(),
        };
        assert!(validate_envelope(&ok).is_ok());
        let mut bad = EnvelopeRequest {
            to: None,
            ephemeral_public_key: String::new(),
            nonce: "BBBB".into(),
            ciphertext: "C".repeat(64),
            message_id: "m1".into(),
        };
        assert!(validate_envelope(&bad).is_err());
        bad.ephemeral_public_key = "AAAA".into();
        bad.ciphertext = "\u{5bc6}\u{6587}".into();
        assert!(validate_envelope(&bad).is_err());
        bad.ciphertext = "C".repeat(MAX_ENVELOPE_BYTES + 1);
        assert!(validate_envelope(&bad).is_err());
    }

    #[tokio::test]
    async fn v1_json_accepts_existing_field_names_and_optional_fields() {
        use axum::body::Body;
        use axum::http::Request;
        use http_body_util::BodyExt;
        use tower::ServiceExt;

        let state = temp_state();
        let path = state.data.clone();
        let app = router(state);
        let created = app
            .clone()
            .oneshot(
                Request::post("/v1/spaces")
                    .header(CONTENT_TYPE, "application/vnd.qingniao+json; charset=utf-8")
                    .body(Body::from(r#"{"name":"Old client","publicKey":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(created.status(), StatusCode::OK);
        assert_eq!(created.headers()[CONTENT_TYPE], "application/json");
        let bytes = created.into_body().collect().await.unwrap().to_bytes();
        let auth: Value = nextjson::from_slice(&bytes).unwrap();
        let token = auth["token"].as_str().unwrap();
        assert!(auth["spaceId"].as_str().is_some());
        assert!(auth["pairingCode"].as_str().is_some());

        let pushed = app
            .clone()
            .oneshot(
                Request::post("/v1/envelopes")
                    .header(CONTENT_TYPE, "application/json")
                    .header("authorization", format!("Bearer {token}"))
                    .body(Body::from(
                        r#"{"ephemeralPublicKey":"AAAA","nonce":"BBBB","ciphertext":"CCCCCCCCCCCCCCCCCCCCCCCC"}"#,
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(pushed.status(), StatusCode::OK);
        let loaded = Store::load(&path);
        let envelope = &loaded.spaces[auth["spaceId"].as_str().unwrap()].envelopes[0];
        assert_eq!(envelope.to, None);
        assert!(envelope.message_id.is_empty());
        std::fs::remove_file(&*path).unwrap();

        for (kind, body, status) in [
            ("text/plain", "{}", StatusCode::UNSUPPORTED_MEDIA_TYPE),
            ("application/json", "{", StatusCode::BAD_REQUEST),
            ("application/json", "{}", StatusCode::UNPROCESSABLE_ENTITY),
        ] {
            let response = app
                .clone()
                .oneshot(
                    Request::post("/v1/spaces")
                        .header(CONTENT_TYPE, kind)
                        .body(Body::from(body))
                        .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(response.status(), status);
        }
        let oversized = app
            .oneshot(
                Request::post("/v1/spaces")
                    .header(CONTENT_TYPE, "application/json")
                    .body(Body::from(" ".repeat(64 * 1024 + 1)))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(oversized.status(), StatusCode::PAYLOAD_TOO_LARGE);
    }

    #[tokio::test]
    async fn health_endpoint_responds() {
        use http_body_util::BodyExt;
        use tower::ServiceExt;

        let state = temp_state();
        let response = router(state)
            .oneshot(
                axum::http::Request::builder()
                    .uri("/v1/health")
                    .body(axum::body::Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::OK);
        let bytes = response.into_body().collect().await.unwrap().to_bytes();
        let json: nextjson::Value = nextjson::from_slice(&bytes).unwrap();
        assert_eq!(json["ok"].as_bool(), Some(true));
        assert_eq!(json["protocol"].as_u64(), Some(1));
    }
}
