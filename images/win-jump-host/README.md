# Jump Host / Bastion

Windows Server 2022 image for a session-broker bastion, built from the shared `server2k22`
OpenStack base like `images/win-fileserver/`. No application-layer content — no OT protocol
stack. The outbound block into the OT subnet is not part of the image: each scenario adds
it at deploy time (`postCommand` in its `cave.json`), since the OT address is scenario layout.

## What this image adds over the base

- The shared Windows baseline (`win-common/base-access.yml` + `base-finalize.yml`).
- Hostname `JMP01`.
- `unattend.xml` with a **host-specific** `caveadmin` password, not the fleet-wide one.
- A dedicated **`jump_operator`** local admin account, fixed password, baked in.
