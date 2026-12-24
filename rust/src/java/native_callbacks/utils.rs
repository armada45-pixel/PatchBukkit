use super::CALLBACK_CONTEXT;
use crate::{
    proto::patchbukkit::common::Uuid as ProtoUuid,
    wit::{WitPlayer, to_wit_uuid},
};
use std::cell::Cell;
use std::ffi::{CStr, c_char};
use std::sync::atomic::{AtomicU32, Ordering};

static NATIVE_BRIDGE_WRITE_ACTIVE: AtomicU32 = AtomicU32::new(0);

thread_local! {
    static ACTIVE_EVENT_PLAYER: Cell<Option<(uuid::Uuid, *const WitPlayer)>> = const { Cell::new(None) };
}

thread_local! {
    static SENT_CAPTURE: std::cell::RefCell<Option<(uuid::Uuid, Vec<(i32, Vec<u8>)>)>> =
        const { std::cell::RefCell::new(None) };
}

/// Runs `f` for one outbound packet of `player` and returns the packets Java writes to that player meanwhile,
/// instead of queueing them behind everything Pumpkin has queued already.
pub(crate) fn capture_sent_packets<R>(
    player: uuid::Uuid,
    f: impl FnOnce() -> R,
) -> (R, Vec<(i32, Vec<u8>)>) {
    struct Restore(Option<(uuid::Uuid, Vec<(i32, Vec<u8>)>)>);
    impl Drop for Restore {
        fn drop(&mut self) {
            SENT_CAPTURE.set(self.0.take());
        }
    }
    let _outer = Restore(SENT_CAPTURE.replace(Some((player, Vec::new()))));
    let result = f();
    let captured = SENT_CAPTURE.take();
    (
        result,
        captured.map_or_else(Vec::new, |(_, packets)| packets),
    )
}

/// Queues an already framed packet (varint id + payload), or hands it to the running capture.
pub(crate) fn send_framed_packet(player: &WitPlayer, player_uuid: uuid::Uuid, framed: &[u8]) {
    let captured = SENT_CAPTURE.with_borrow_mut(|capture| match capture {
        Some((id, packets)) if *id == player_uuid => split_packet_id(framed)
            .map(|(id, payload)| packets.push((id, payload.to_vec())))
            .is_some(),
        _ => false,
    });
    if !captured && let Some(java) = player.as_java() {
        java.send_raw_packet_data_unobserved(framed);
    }
}

fn split_packet_id(framed: &[u8]) -> Option<(i32, &[u8])> {
    let mut id = 0u32;
    for (i, byte) in framed.iter().take(5).enumerate() {
        id |= u32::from(byte & 0x7F) << (7 * i);
        if byte & 0x80 == 0 {
            return Some((id as i32, &framed[i + 1..]));
        }
    }
    None
}

/// What Pumpkin does with an outbound packet after Java's pipeline ran: `true` = drop it. `written` keeps what goes
/// out right after it. Pumpkin tracks the chunk batch (`chunk_flow`) by its own packets, and drops every chunk of a
/// batch whose start was cancelled, so there it always sends its own copy.
pub(crate) fn settle_sent_packet(
    packet_id: i32,
    payload: &[u8],
    chunk_flow: bool,
    written: &mut Vec<(i32, Vec<u8>)>,
) -> bool {
    // shortcut: a plugin's change to a chunk packet is not sent, until Pumpkin takes a replacement payload.
    let own = if chunk_flow {
        written.iter().position(|(id, _)| *id == packet_id)
    } else {
        written
            .first()
            .is_some_and(|(id, data)| *id == packet_id && data == payload)
            .then_some(0)
    };
    match own {
        Some(i) => {
            written.remove(i);
            false
        }
        None => true,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn untouched_packets_and_chunk_batches_stay_with_pumpkin() {
        assert_eq!(split_packet_id(&[0x86, 0x01, 9]), Some((134, &[9u8][..])));
        let settle = |chunk_flow, mut written: Vec<(i32, Vec<u8>)>| {
            let cancelled = settle_sent_packet(13, &[1], chunk_flow, &mut written);
            (cancelled, written)
        };
        assert_eq!(
            settle(false, vec![(13, vec![1]), (5, vec![])]),
            (false, vec![(5, vec![])])
        );
        // changed, or after a plugin's packet: the plugin's order and bytes win
        assert_eq!(
            settle(false, vec![(13, vec![2])]),
            (true, vec![(13, vec![2])])
        );
        assert!(settle(false, vec![(5, vec![]), (13, vec![1])]).0);
        assert_eq!(
            settle(true, vec![(5, vec![]), (13, vec![2])]),
            (false, vec![(5, vec![])])
        );
        assert_eq!(settle(true, vec![]), (true, vec![]));
    }
}

pub(crate) struct NativeBridgeWriteGuard;

impl NativeBridgeWriteGuard {
    pub(crate) fn enter() -> Self {
        NATIVE_BRIDGE_WRITE_ACTIVE.fetch_add(1, Ordering::AcqRel);
        Self
    }
}

impl Drop for NativeBridgeWriteGuard {
    fn drop(&mut self) {
        NATIVE_BRIDGE_WRITE_ACTIVE.fetch_sub(1, Ordering::AcqRel);
    }
}

/// Scopes an event-owned `&WitPlayer` on the current thread so Java callbacks fired during
/// early lifecycle events (such as `PlayerLoginEvent` / `PlayerJoinEvent`, before the player is
/// registered in `server.get_player_by_uuid`) can still resolve the player without leaking handles.
pub(crate) struct EventPlayerGuard<'a> {
    prev: Option<(uuid::Uuid, *const WitPlayer)>,
    _marker: std::marker::PhantomData<&'a WitPlayer>,
}

impl<'a> EventPlayerGuard<'a> {
    pub(crate) fn enter(uuid: uuid::Uuid, player: &'a WitPlayer) -> Self {
        let prev =
            ACTIVE_EVENT_PLAYER.with(|c| c.replace(Some((uuid, std::ptr::from_ref(player)))));
        Self {
            prev,
            _marker: std::marker::PhantomData,
        }
    }
}

impl Drop for EventPlayerGuard<'_> {
    fn drop(&mut self) {
        ACTIVE_EVENT_PLAYER.with(|c| c.set(self.prev));
    }
}

#[must_use]
pub(crate) fn is_in_native_bridge_write() -> bool {
    NATIVE_BRIDGE_WRITE_ACTIVE.load(Ordering::Acquire) > 0
}

#[must_use]
pub fn get_string(str_ptr: *const c_char) -> String {
    unsafe { CStr::from_ptr(str_ptr).to_string_lossy().into_owned() }
}

pub fn with_player_uuid<F, R>(player_uuid: uuid::Uuid, f: F) -> Option<R>
where
    F: FnOnce(&WitPlayer) -> R,
{
    let ctx = CALLBACK_CONTEXT.get()?;
    if let Some(player) = ctx.server.get_player_by_uuid(to_wit_uuid(player_uuid)) {
        return Some(f(&player));
    }

    let scoped_ptr = ACTIVE_EVENT_PLAYER.with(|c| match c.get() {
        Some((id, ptr)) if id == player_uuid => Some(ptr),
        _ => None,
    });
    scoped_ptr.map(|ptr| {
        // SAFETY: `EventPlayerGuard` guarantees `ptr` stays valid for the duration of the
        // enclosing event callback on this thread.
        f(unsafe { &*ptr })
    })
}

pub fn with_player<F, R>(proto_uuid: Option<&ProtoUuid>, f: F) -> Option<R>
where
    F: FnOnce(&WitPlayer) -> R,
{
    let uuid_str = &proto_uuid?.value;
    let player_uuid = uuid::Uuid::parse_str(uuid_str).ok()?;
    with_player_uuid(player_uuid, f)
}
