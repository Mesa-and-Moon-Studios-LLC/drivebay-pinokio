import { definePlugin } from "nitro";
import { installRemoteDesktopUpgradeHook } from "../../src/lib/remote-desktop/attach.server";

/**
 * Hooks WebSocket upgrades on Drivebay's existing port.
 * The RFB server itself stays off until the feature flag is on and a session starts.
 */
export default definePlugin(() => {
  installRemoteDesktopUpgradeHook();
});
