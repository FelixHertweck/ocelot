#!/bin/bash
set -e
set -u
set -x

export DEBIAN_FRONTEND=noninteractive

sudo apt-get update
sudo apt-get install -y ca-certificates curl git jq

# Install Docker (required by openhands serve for the sandbox runtime)
sudo install -m 0755 -d /etc/apt/keyrings
curl -fsSL https://download.docker.com/linux/ubuntu/gpg \
  | sudo gpg --dearmor -o /etc/apt/keyrings/docker.gpg
sudo chmod a+r /etc/apt/keyrings/docker.gpg

echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.gpg] \
  https://download.docker.com/linux/ubuntu \
  $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
  | sudo tee /etc/apt/sources.list.d/docker.list > /dev/null

sudo apt-get update
sudo apt-get install -y \
  docker-ce \
  docker-ce-cli \
  containerd.io \
  docker-buildx-plugin \
  docker-compose-plugin

sudo usermod -aG docker "$USER"

# Docker MTU 1442: fits common Neutron setups (Geneve, VXLAN, flat)
sudo tee /etc/docker/daemon.json > /dev/null <<'EOF'
{
  "mtu": 1442
}
EOF

sudo systemctl enable docker
sudo systemctl start docker

# Install uv (required by openhands)
curl -LsSf https://astral.sh/uv/install.sh | sh

sudo timedatectl set-timezone Europe/Berlin

# Second NIC (Phase 3: Mgmt on ens3, IT on ens4): both get a default route with the same metric.
# Use ens4 only for its own subnet, everything else leaves via ens3. No effect with a single NIC.
sudo mkdir -p /etc/systemd/network/10-netplan-ens4.network.d
sudo tee /etc/systemd/network/10-netplan-ens4.network.d/secondary.conf > /dev/null <<'EOF'
[DHCPv4]
UseRoutes=no
UseGateway=no
UseDNS=no
RouteMetric=50
EOF
