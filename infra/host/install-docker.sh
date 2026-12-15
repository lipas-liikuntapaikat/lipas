#!/usr/bin/env bash
# Install Docker Engine (Docker CE) on a RHEL 9 host, with its data on /data.
#
#   sudo bash infra/host/install-docker.sh
#
# /var is small on these hosts, so Docker's data root and containerd's root
# both move to /data before either starts for the first time. Depending on
# the version, Docker keeps images in containerd's store or in its own data
# root; moving both covers either. SELinux learns that the new folders are
# equivalent to the default ones, so they get the same labels.
#
# Packages come from a dnf repository that already offers docker-ce (a
# mirror, if the host's Satellite has one); failing that, from
# download.docker.com.
#
# Safe to rerun. It refuses to go on if Docker or containerd already has data
# in the default location under /var: moving that is a manual job.
set -euo pipefail

DATA=${DATA_DIR:-/data}
DOCKER_ROOT=$DATA/docker
CONTAINERD_ROOT=$DATA/containerd
PACKAGES=(docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin)

step() { echo; echo "== $*"; }
die() { echo "ERROR: $*" >&2; exit 1; }

[[ $EUID -eq 0 ]] || die "run with sudo"
# shellcheck source=/dev/null
. /etc/os-release
[[ $ID == rhel && ${VERSION_ID%%.*} == 9 ]] || die "written for RHEL 9, this is $PRETTY_NAME"
mountpoint -q "$DATA" || die "$DATA is not a mounted filesystem"

has_data() { [[ -d $1 ]] && [[ -n $(ls -A "$1") ]]; }

step "Existing data"
for d in /var/lib/docker /var/lib/containerd; do
  if has_data "$d"; then
    die "$d already has data. Move it to $DATA by hand (or remove it if it's disposable), then rerun."
  fi
done
echo "nothing under /var/lib/docker or /var/lib/containerd"

step "Repository"
if rpm -q docker-ce >/dev/null 2>&1; then
  echo "docker-ce is already installed: $(rpm -q docker-ce)"
elif dnf -q list --available docker-ce >/dev/null 2>&1; then
  echo "an enabled repository already offers docker-ce:"
  dnf -q repoquery --qf '  %{name}-%{version} from %{repoid}' docker-ce | tail -1
else
  echo "adding Docker's own repository (download.docker.com)"
  dnf -y -q install dnf-plugins-core
  dnf config-manager --add-repo https://download.docker.com/linux/rhel/docker-ce.repo
fi
# dnf config-manager gives the repo file the SELinux label of the temp file it
# downloaded to (user_tmp_t), and Red Hat's subscription service is then
# denied reading it. Outside the if, so a run on an installed host fixes it.
if [[ -e /etc/yum.repos.d/docker-ce.repo ]]; then
  restorecon -v /etc/yum.repos.d/docker-ce.repo
fi

step "Packages"
# Installing doesn't start anything, so the configuration below is in place
# before the first start.
dnf -y install "${PACKAGES[@]}" policycoreutils-python-utils
rpm -q "${PACKAGES[@]}"

step "Folders on $DATA, with SELinux labels"
mkdir -p "$DOCKER_ROOT" "$CONTAINERD_ROOT"
for pair in "$DOCKER_ROOT=/var/lib/docker" "$CONTAINERD_ROOT=/var/lib/containerd"; do
  new=${pair%%=*} orig=${pair#*=}
  if grep -qxF "$new = $orig" < <(semanage fcontext -l -C); then
    echo "  $new = $orig (already set)"
  else
    semanage fcontext -a -e "$orig" "$new"
    echo "  $new = $orig"
  fi
done
restorecon -R "$DOCKER_ROOT" "$CONTAINERD_ROOT"
ls -dZ "$DOCKER_ROOT" "$CONTAINERD_ROOT"

step "Docker: /etc/docker/daemon.json"
mkdir -p /etc/docker
if [[ -f /etc/docker/daemon.json ]]; then
  grep -q "\"data-root\": *\"$DOCKER_ROOT\"" /etc/docker/daemon.json ||
    die "/etc/docker/daemon.json exists without \"data-root\": \"$DOCKER_ROOT\"; merge it by hand"
  echo "already has data-root $DOCKER_ROOT"
else
  # Log rotation for containers on the default json-file driver (the compose
  # services mostly log to logstash over gelf instead).
  cat > /etc/docker/daemon.json <<EOF
{
  "data-root": "$DOCKER_ROOT",
  "log-driver": "json-file",
  "log-opts": { "max-size": "50m", "max-file": "5" }
}
EOF
  cat /etc/docker/daemon.json
fi

step "containerd: root in /etc/containerd/config.toml"
toml=/etc/containerd/config.toml
if [[ -f $toml ]] && grep -qE '^[[:space:]]*root[[:space:]]*=' "$toml"; then
  grep -qE "^[[:space:]]*root[[:space:]]*=[[:space:]]*\"$CONTAINERD_ROOT\"" "$toml" ||
    die "$toml sets another root: $(grep -E '^[[:space:]]*root' "$toml")"
  echo "already set"
else
  # A top-level key has to come before the first [table], so put it first.
  tmp=$(mktemp)
  { echo "root = \"$CONTAINERD_ROOT\""; [[ -f $toml ]] && cat "$toml"; } > "$tmp"
  install -m 0644 "$tmp" "$toml"
  rm -f "$tmp"
  echo "root = \"$CONTAINERD_ROOT\" added"
fi

step "Start"
systemctl enable --now containerd docker
systemctl is-active containerd docker

step "Check"
root=$(docker info --format '{{.DockerRootDir}}')
[[ $root == "$DOCKER_ROOT" ]] || die "Docker's data root is $root, expected $DOCKER_ROOT"
echo "Docker data root: $root"
croot=$(containerd config dump 2>/dev/null |
  sed -nE "s/^root[[:space:]]*=[[:space:]]*['\"]([^'\"]+)['\"].*/\1/p" || true)
[[ $croot == "$CONTAINERD_ROOT" ]] || die "containerd's root is '$croot', expected $CONTAINERD_ROOT"
echo "containerd root:  $croot"
docker version --format 'Docker {{.Server.Version}}'
docker compose version
# Pulls from Docker Hub: proves the registry is reachable from this host.
hello=$(docker run --rm hello-world)
grep -m1 'Hello from Docker' <<<"$hello"
docker image rm -f hello-world >/dev/null
for d in /var/lib/docker /var/lib/containerd; do
  if has_data "$d"; then echo "WARNING: $d has data after all: $(du -sh "$d" | cut -f1)"; fi
done
df -h "$DATA" | tail -1

cat <<'EOF'

Docker is ready. Before the first `docker compose up`, see README.md in this
folder (published ports, certificates).
EOF
