#!/usr/bin/env bash
# Base preparation of a RHEL 9 host for the LIPAS stack. Safe to run again.
#
#   sudo bash infra/host/prepare-host.sh
#
# - opens http and https in firewalld (port 80 is needed permanently: it
#   serves the http -> https redirects and Let's Encrypt's challenges)
# - sets vm.max_map_count for Elasticsearch
# - gives /data an SELinux label if it has none
# - bind-mounts the checkout in /data/lipas to /var/lipas
# - makes the checkout's tracked files readable for containers' own users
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
die() { echo "ERROR: $*" >&2; exit 1; }

step "Packages"
# git: the checkout. bind-utils: dig, for DNS checks at cutover.
# policycoreutils-python-utils: semanage, used by install-docker.sh.
# wget: osrm/update-data.sh downloads the map data with it.
dnf -y -q install git bind-utils policycoreutils-python-utils openssl wget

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

step "Checkout: /var/lipas"
# Deploys, cron jobs and the systemd unit work in /var/lipas, but /var is
# small on these hosts. The checkout lives in /data/lipas and is bind-mounted
# to /var/lipas, so every caller sees the same path.
#
# Not a symlink: systemd sets no $PWD, so at boot Compose would see the link's
# target (/data/lipas) while deploys see /var/lipas. Compose stores the host
# path of every bind mount and recreates a container when it changes, so each
# reboot would make the next deploy restart postgres, Elasticsearch and the rest.
if [[ ! -d /data ]]; then
  echo "no /data on this host; /var/lipas is left as it is"
else
  [[ -L /var/lipas ]] &&
    die "/var/lipas is a symlink. Remove it with 'sudo rm /var/lipas' (the checkout in /data/lipas stays) and run this again."
  fstab_src=$(findmnt --fstab -n -o SOURCE -M /var/lipas || true)
  [[ -z $fstab_src || $fstab_src == /data/lipas ]] ||
    die "/etc/fstab mounts $fstab_src on /var/lipas, expected /data/lipas"
  if ! mountpoint -q /var/lipas && [[ -d /var/lipas && -n $(ls -A /var/lipas) ]]; then
    die "/var/lipas has files of its own. Move them to /data/lipas, empty /var/lipas and run this again."
  fi
  mkdir -p /data/lipas /var/lipas
  if [[ -z $fstab_src ]]; then
    echo '/data/lipas  /var/lipas  none  bind,x-systemd.requires-mounts-for=/data  0 0' >> /etc/fstab
    systemctl daemon-reload
    echo "added /var/lipas to /etc/fstab"
  fi
  mountpoint -q /var/lipas || mount /var/lipas
  [[ /var/lipas -ef /data/lipas ]] ||
    die "/var/lipas is mounted, but not from /data/lipas: $(findmnt -n -o SOURCE /var/lipas)"
  echo "/var/lipas = /data/lipas ($(findmnt -n -o SOURCE /var/lipas))"
fi

step "Checkout: readable by container users"
# Some containers read checkout files as a non-root user: nginx's workers
# serve webapp/resources/public, and logstash, kibana and postgres's init
# scripts read their config. These hosts set umask 027 for everyone, and sudo
# keeps it, so a clone made with sudo is readable by root only. What git
# tracks is public anyway: let everyone read it. Untracked files, such as
# .env.sh and the TLS key, keep their own modes.
if [[ -d /data/lipas/.git ]]; then
  (
    cd /data/lipas
    chmod a+rx .
    git ls-tree -r -d --name-only -z HEAD | xargs -0 -r chmod a+rx --
    git ls-files -z | xargs -0 -r chmod a+rX --
  )
  mapfile -t private < <(find /data/lipas -path /data/lipas/.git -prune -o -type f ! -perm -o=r -print)
  echo "tracked files are readable by all; ${#private[@]} other file(s) are not"
  if (( ${#private[@]} )); then printf '  %s\n' "${private[@]:0:10}"; fi
else
  echo "no checkout in /data/lipas yet"
fi

step "Disks"
# /var is small on these hosts: Docker data and the checkout belong on /data.
df -h / /var /data 2>/dev/null || df -h
echo "SELinux: $(getenforce)"
