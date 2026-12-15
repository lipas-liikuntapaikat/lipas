#!/usr/bin/env bash
# Base preparation of a RHEL 9 host for the LIPAS stack. Safe to run again.
#
#   sudo bash infra/host/prepare-host.sh
#
# - opens http and https in firewalld (port 80 is needed permanently: it
#   serves the http -> https redirects and Let's Encrypt's challenges)
# - sets vm.max_map_count for Elasticsearch
# - gives /data an SELinux label if it has none
# - installs the tools the other scripts and the deploy use
#
# Docker comes from install-docker.sh, certificates from letsencrypt.sh.
set -euo pipefail

[[ $EUID -eq 0 ]] || { echo "run with sudo" >&2; exit 1; }
# shellcheck source=/dev/null
. /etc/os-release
if [[ $ID != rhel || ${VERSION_ID%%.*} != 9 ]]; then
  echo "written for RHEL 9, this is $PRETTY_NAME" >&2
  exit 1
fi

step() { echo; echo "== $*"; }

step "Packages"
# git: the checkout. bind-utils: dig, for DNS checks at cutover.
# policycoreutils-python-utils: semanage, used by install-docker.sh.
dnf -y -q install git bind-utils policycoreutils-python-utils openssl

step "Firewall: http + https"
if systemctl is-active --quiet firewalld; then
  firewall-cmd -q --permanent --add-service=http --add-service=https
  firewall-cmd -q --reload
  echo "public zone services: $(firewall-cmd --list-services)"
else
  echo "firewalld is not running; nothing to open"
fi

step "Elasticsearch: vm.max_map_count"
cat > /etc/sysctl.d/90-lipas-elasticsearch.conf <<'EOF'
# Elasticsearch refuses to start below 262144.
vm.max_map_count = 262144
EOF
sysctl -q -p /etc/sysctl.d/90-lipas-elasticsearch.conf
echo "vm.max_map_count = $(sysctl -n vm.max_map_count)"

step "SELinux label on /data"
# A filesystem made without labels shows up as unlabeled_t, and files created
# in it inherit that. Label it once, best while /data is still empty. Not on
# later runs: restorecon -R would also undo the labels that Docker's :z bind
# mounts put on folders under /data/lipas.
if [[ -d /data ]]; then
  if [[ $(stat -c %C /data) == *:unlabeled_t:* ]]; then
    restorecon -R /data
    echo "labelled /data"
  else
    echo "already labelled"
  fi
  ls -dZ /data
else
  echo "no /data on this host"
fi

step "Disks"
# /var is small on these hosts: Docker data and the checkout belong on /data.
df -h / /var /data 2>/dev/null || df -h
echo "SELinux: $(getenforce)"
