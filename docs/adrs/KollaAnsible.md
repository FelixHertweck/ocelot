# ADR: Underlying Cloud Infrastructure (Kolla-Ansible over MicroStack)

**Date:** December 2, 2026  
**Status:** Accepted  
**Context Area:** Cloud Infrastructure, CAVE Framework Deployment, OpenStack

## 1. Context and Problem Statement
[Microstack.md](Microstack.md) chose MicroStack (beta snap) as the single-node OpenStack backend. In practice, several problems appeared that required custom patches and made the environment hard to reproduce. We needed a backend that is maintained, reproducible and works with the CAVE wrapper, without tying OCELOT to one OpenStack implementation.

## 2. Decision
We recommend **Kolla-Ansible** (all-in-one, containerized, Ubuntu 24.04) as the OpenStack backend. OCELOT itself stays **backend-agnostic**: any OpenStack supported by CAVE (managed or self-hosted) can be used. The install guide lives in the [CAVE Infrastructure Docker](https://github.com/FelixHertweck/cave-infrastructure-docker) repository.

## 3. Rationale

### 3.1. MicroStack Issues Hit in Practice
* The OVN metadata agent failed on newer kernels and required a patch (`fix_ovn_metadata.sh`).
* The snap ships a 2M OVMF firmware, which caused black screens for Windows VMs (required `ovmf-snap.sh`).
* MicroStack is no longer updated: the beta snap receives no new OpenStack releases or fixes, and Canonical has replaced it with Sunbeam. Staying on it would freeze the testbed on an aging, unpatched OpenStack version.

### 3.2. Advantages of Kolla-Ansible
* **Upstream project:** Kolla-Ansible is part of the official OpenStack ecosystem.
* **Host isolation:** All services run in containers, giving the same isolation benefit as the snap.
* **Reproducibility:** The configuration lives in `globals.yml`; changes are applied with `kolla-ansible reconfigure`.
* **Networking:** Open vSwitch ML2 avoids the OVN metadata issue. A single-NIC VM is possible by using a veth pair (`network.sh`).

## 4. Consequences

### Positive
* A maintained, reproducible backend without custom firmware or metadata patches.
* OCELOT is no longer coupled to a specific OpenStack implementation.

### Negative / Trade-offs
* More manual steps than MicroStack: host network script, quotas and external network creation.
* The `master` branch images are test images (`--use-test-images`).

## 5. Documentation Conventions
Backend-specific setup (install guides, host network scripts) lives in the [CAVE Infrastructure Docker](https://github.com/FelixHertweck/cave-infrastructure-docker) repository, not in OCELOT. Where OCELOT documentation has to mention one backend, the note is labeled with a prefix such as **[Kolla]** or **[MicroStack]**. Unlabeled documentation applies to any backend.
