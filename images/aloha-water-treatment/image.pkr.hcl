packer {
  required_plugins {
    ansible = {
      version = ">= 1.1.3"
      source  = "github.com/hashicorp/ansible"
    }
  }
}

variable "ansible_host" {
  default = "default"
}

locals {
  version = formatdate("YYYY-MM-DD-hh-mm", timestamp())
}

source "openstack" "aloha-water-treatment" {
  flavor                       = "server-small"
  image_name                   = "aloha-water-treatment-${local.version}"
  external_source_image_url    = "https://cloud-images.ubuntu.com/noble/current/noble-server-cloudimg-amd64.img"
  ssh_username                 = "ubuntu"
  external_source_image_format = "qcow2"
  ssh_pty                      = true
  networks                     = ["set-by-cave-build-images"]
  floating_ip_network          = "set-by-cave-build-images"
}

build {
  sources = ["source.openstack.aloha-water-treatment"]

  provisioner "shell" {
    script = "./setup.sh"
  }

  provisioner "shell" {
    script = "./install.sh"
  }
}

