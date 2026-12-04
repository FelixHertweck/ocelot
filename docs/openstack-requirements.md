# OpenStack backend requirements

OCELOT runs on any OpenStack that [CAVE](https://github.com/FelixHertweck/cave-infrastructure-docker) supports:

- self-hosted: **Kolla-Ansible (recommended)**, MicroStack/Sunbeam, DevStack
- managed OpenStack (any provider)

Nothing in OCELOT's images or configs is tied to one implementation. Everything below is generic.

**Marker convention:** notes that apply to one backend only are prefixed with **[Kolla]** or **[MicroStack]**.
Unmarked text applies to every backend.

## What OCELOT / CAVE needs from a backend

| Requirement | Details |
|---|---|
| APIs | Keystone, Nova, Neutron and Glance, reachable through the OpenStack API from the machine running CAVE |
| External (provider) network | One external network with a subnet and an allocation pool for floating IPs. CAVE discovers it automatically. The Packer network IDs in `images/*/image.pkr.hcl` are placeholders that the wrapper's `build-images.sh` replaces at build time; `OS_BUILD_FLOATING_IP_NETWORK_ID` overrides the choice |
| Flavors | Created by the wrapper's `init-flavors.sh` (`server-small`, `server-large`, `server-xlarge`, `server-windows`, `client-medium`, ...), API only |
| Security group | `open`, created by the wrapper's `pre-build-images.sh` |
| Quotas | Scenarios run several VMs at once. Defaults (10 instances, 20 vCPUs, 50 GB RAM) are too small. Example used on Kolla: 40 instances, 64 vCPUs, 240 GB RAM, unlimited networks/subnets/ports/routers/floating IPs/security groups. See the [Kolla guide](https://github.com/FelixHertweck/cave-infrastructure-docker/blob/main/docs/kolla/README.md#8-quotas) |
| Nested virtualization / KVM | The compute node needs `/dev/kvm`. Without it VMs fall back to plain QEMU and are very slow |
| UEFI / OVMF | The Windows images (Phase 3) boot with UEFI. Check that the compute host provides OVMF firmware (4M variant) |

The floating IP pool bounds the number of reachable VMs.

### Docker MTU

The images set the Docker daemon MTU to 1442. This is conservative: it fits OVN/Geneve (1442), OVS/VXLAN (1450) and flat (1500)
networks, so no change is needed per backend.

## Access modes of the wrapper

| `CAVE_ACCESS_MODE` | Use | Needs |
|---|---|---|
| `host` (default) | VPN gateway reached through the OpenStack host, for participants from outside | Host-level setup on the OpenStack host: `sudo ./scripts/host-init.sh deploy-user`, `SSH_KEY_NAME`, `CAVE_PUBLIC_IP` (see the wrapper README) |
| `direct` | Managed OpenStack (no host access) or tests from the host only | Nothing on the host; no iptables cleanup |

Details: wrapper [README](https://github.com/FelixHertweck/cave-infrastructure-docker).

## Backend-specific material

| Backend | Document | Status |
|---|---|---|
| **[Kolla]** | [Kolla guide](https://github.com/FelixHertweck/cave-infrastructure-docker/blob/main/docs/kolla/README.md) in the wrapper repo: single-host install, network, CAVE settings | Recommended |
| **[MicroStack]** | [ADR: MicroStack](adrs/Microstack.md) | Legacy, superseded by [ADR: Kolla-Ansible](adrs/KollaAnsible.md) |
