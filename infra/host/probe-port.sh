#!/usr/bin/env bash
# Answer plain HTTP on a port so you can test from the Internet that the
# network lets it through to this host. Run it before anything else listens
# on the port.
#
#   sudo bash infra/host/probe-port.sh 80
#
# Then from OUTSIDE the server's network (a phone on mobile data is the
# simplest; a VPN may send your laptop's traffic through the same network):
#
#   http://<public-address>:<port>/   ->  "hello from <host> on port <port>"
#
# Each request prints a log line with the client address. Your own public
# address means client addresses reach the host as they are; a private
# (10.x) address means a NAT or load balancer in front hides them.
#
# Ctrl-C stops it and undoes the temporary firewall opening.
set -euo pipefail

PORT=${1:-80}
[[ $PORT =~ ^[0-9]+$ ]] || { echo "usage: $0 [port]" >&2; exit 2; }
[[ $EUID -eq 0 ]] || { echo "run with sudo" >&2; exit 1; }

if [[ -n $(ss -Hltn "sport = :$PORT") ]]; then
  echo "something already listens on port $PORT:" >&2
  ss -ltnp "sport = :$PORT" >&2
  exit 1
fi

dir=$(mktemp -d)
echo "hello from $(hostname -s) on port $PORT" > "$dir/index.html"

opened=no
if systemctl is-active --quiet firewalld && ! firewall-cmd -q --query-port="$PORT/tcp"; then
  # Runtime only: gone on the next reload or reboot, even if cleanup is skipped.
  firewall-cmd -q --add-port="$PORT/tcp"
  opened=yes
fi

cleanup() {
  if [[ $opened == yes ]]; then
    firewall-cmd -q --remove-port="$PORT/tcp" || true
  fi
  rm -f "$dir/index.html"
  rmdir "$dir" || true
}
trap cleanup EXIT
trap 'exit 130' INT TERM

echo "Serving on port $PORT (firewall opened by this script: $opened). Ctrl-C to stop."
# --directory: serve only the hello file, never the current folder.
python3 -m http.server "$PORT" --directory "$dir"
