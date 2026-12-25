use std::sync::{LazyLock, Mutex};

use crate::{
    commands::register_java_wit_command,
    java::native_callbacks::utils::with_player_uuid,
    proto::patchbukkit::command::{ExecuteCommandRequest, RegisterCommandRequest},
    wit::WitServerCommandSender,
};

static COMMAND_REGISTER_LOCK: LazyLock<Mutex<()>> = LazyLock::new(|| Mutex::new(()));

pub fn ffi_native_bridge_execute_command_impl(request: ExecuteCommandRequest) -> Option<()> {
    let ctx = super::CALLBACK_CONTEXT.get()?;
    // The command can fire events on another thread while this one waits for it.
    let _call = crate::java::jvm::worker::enter_host_call();
    if request.player_uuid.is_empty() {
        ctx.server
            .execute_command(&request.command, WitServerCommandSender::Console);
    } else {
        let uuid = uuid::Uuid::parse_str(&request.player_uuid).ok()?;
        with_player_uuid(uuid, |player| player.perform_command(&request.command));
    }
    Some(())
}

pub fn ffi_native_bridge_register_command_impl(request: RegisterCommandRequest) -> Option<()> {
    let Some(context) = super::CALLBACK_CONTEXT.get() else {
        tracing::warn!(
            "Failed to register command '{}': CALLBACK_CONTEXT is not initialized",
            request.cmd_name
        );
        return None;
    };

    let cmd_name = request.cmd_name;
    let aliases = request.aliases;
    let description = request.description;
    let plugin_name = request.plugin_name;
    let command_tx = context.command_tx.clone();
    let plugin_context = context.plugin_context.clone();

    tracing::info!(
        "Registering Bukkit command '{}' from plugin '{}' (aliases: {:?})",
        cmd_name,
        plugin_name,
        aliases
    );

    let cmd_clean = cmd_name.trim().trim_start_matches('/').trim().to_string();
    if cmd_clean.is_empty() {
        return Some(());
    }

    let primary_name = cmd_clean.clone();

    let mut alias_names: Vec<String> = Vec::new();
    let slash_primary = format!("/{cmd_clean}");
    if !alias_names.contains(&slash_primary) {
        alias_names.push(slash_primary);
    }

    for alias in aliases {
        let a_clean = alias.trim().trim_start_matches('/').trim().to_string();
        if !a_clean.is_empty() && !a_clean.contains(':') {
            if a_clean != primary_name && !alias_names.contains(&a_clean) {
                alias_names.push(a_clean.clone());
            }
            let a_slash = format!("/{a_clean}");
            if a_slash != primary_name && !alias_names.contains(&a_slash) {
                alias_names.push(a_slash);
            }
        }
    }

    // No permission of our own: the command checks its Bukkit permission when it runs, and Pumpkin would ask Java for
    // each of the thousands of commands every time it sends a player the command tree.
    {
        let _guard = COMMAND_REGISTER_LOCK.lock().unwrap();
        register_java_wit_command(
            &plugin_context,
            primary_name.clone(),
            &alias_names,
            &description,
            "",
            command_tx,
        );
    }

    tracing::info!(
        "Successfully registered command '{}' with aliases {:?}",
        primary_name,
        alias_names
    );

    Some(())
}
