# Home Assistant

Home Assistant is optional. JARVIS Community Edition uses the Home Assistant REST API
only. It does not replace Home Assistant, edit its configuration, or copy an owner's
automations. You point it at **your** Home Assistant.

## Enable it

You need:

- your Home Assistant URL (for example `http://homeassistant.local:8123` or a trusted
  HTTPS URL);
- a **long-lived access token** created in Home Assistant under your user profile →
  Security → Long-lived access tokens.

In the setup wizard or **Settings → Home Assistant**:

1. Tick **Enable Home Assistant**.
2. Enter the URL and token.
3. Leave **Allow control** off for read-only access. Turn it on only if you want the
   assistant and HUD to change ordinary devices.
4. Press **Test connection**. The hub calls `/api/` and `/api/states` and reports how
   many entities it can see.

Use a dedicated Home Assistant user for JARVIS where possible (non-administrator if your
HA setup supports it), and give that user its own token. Keep the token in JARVIS's data
folder private.

If your HA uses HTTPS with a self-signed certificate, Node's HTTPS client may reject it.
Use a certificate your server trusts, or keep HA on a trusted local HTTP address. The
hub does not disable TLS verification.

## What read-only mode does

- Shows Home Assistant entities in the HUD's **Home** panel.
- Lets the assistant search entities and read their state when you ask about the house.
- It does **not** call services, toggle devices, or create approvals.

## What control mode does

When **Allow control** is on:

- The HUD Home panel can call ordinary services directly (an explicit button press).
- The assistant can prepare a Home Assistant action from chat. **All chat/agent requests
  use an approval flow:** JARVIS creates a proposal, shows it in the HUD and sends a
  notification with **Approve / Decline** to the paired phone. The action runs only after
  approval.
- Approving executes the service once. Duplicate/concurrent approvals are rejected.
- Every request/approval is recorded in `audit.jsonl`.

### Allowed actions

Only a deliberately narrow list is allowed. The hub refuses anything else even if a
model asks for it:

| Domain | Allowed services |
|---|---|
| `light` | `turn_on`, `turn_off`, `toggle` |
| `switch` | `turn_on`, `turn_off`, `toggle` |
| `input_boolean` | `turn_on`, `turn_off`, `toggle` |
| `fan` | `turn_on`, `turn_off`, `toggle`, `set_percentage` |
| `cover` | `open_cover`, `close_cover`, `stop_cover`, `set_cover_position` |
| `climate` | `turn_on`, `turn_off`, `set_temperature`, `set_hvac_mode` |
| `media_player` | `turn_on`, `turn_off`, `media_play_pause`, `media_next_track`, `media_previous_track`, `volume_set`, `volume_mute` |
| `scene` | `turn_on` |
| `humidifier` | `turn_on`, `turn_off` |
| `vacuum` | `start`, `pause`, `return_to_base` |

Service data is restricted to a short allowlist of ordinary fields (brightness,
temperature, hvac_mode, volume, etc.). The entity id must belong to the chosen domain.

**Never available:** locks, alarm control panels, cameras, shell commands, scripts,
notifications, automation/HA configuration edits, arbitrary templates or arbitrary
service data. There is no "authorize everything" switch in this test build.

## Approvals

An approval request appears as:

- **HUD → Approvals / Home** with Accept/Decline, and a notification card.
- A phone notification with actions **Approve** and **Decline**; tapping it answers
  through `/api/notification/<id>/action/<action>`.
- The watch can show it through the phone relay's pending-approval list.

If the action fails (HA unreachable, bad entity, insufficient permissions), the
proposal is marked with the failure, a notification is sent, and nothing is retried.

## API used

The hub calls:

- `GET /api/` — connectivity test;
- `GET /api/states` — entity states;
- `POST /api/services/<domain>/<service>` — approved control actions.

Your Home Assistant must be reachable from the hub machine. The hub binds the Home
Assistant token to its own config; it is not included in logs or API responses (only a
"token is set" flag is returned). You can replace or clear it in Settings.

## Limits

- No WebSocket event subscription, history, logbook, statistics, camera streams, or
  long-lived event memory. The Home panel shows current states.
- No template rendering; entity ids and attributes are read as HA returns them.
- No automations, scripts, scenes editing, configuration backups, SSH, add-ons or
  auto-heal. Those are outside this community edition.
- An entity's state is only as current as the last HA update and the hub's 5-second
  read cache.
- If HA becomes unreachable, JARVIS reports the read-only error and refuses approvals
  that need HA; it does not queue changes for later.
- Control is not safe for locks/alarms/critical systems by design. Keep those in Home
  Assistant directly.
- Home Assistant exposes all entities visible to the token user. Use a dedicated HA user
  if you need to limit what JARVIS can see.

## Troubleshooting

- **401/403** — token wrong/expired or user lacks access; create a new long-lived token.
- **Connection refused/TLS error** — verify URL and network from the hub host; use a
  trusted certificate or local HTTP.
- **"No such entity"** — check entity id/domain and that the token's user can see it.
- **Action after approval fails** — check HA logs and that the service call is valid for
  the domain/entity. The hub's error message is shown in the proposal/notification.
- **Phone notification has no Approve/Decline** — confirm the phone is paired and the
  notification service is connected; use the HUD approval card as a fallback.
