#!/bin/bash
# Run as your normal user. Only tcpdump requires administrator privileges.
set -eu
endpoint=$(/usr/bin/python3 "$(dirname "$0")/check_tls.py" --endpoint)
if ! [[ "$endpoint" =~ ^[0-9.]+:[0-9]+$ ]]; then
  echo "Open one Xfer window with a QR code visible and retry." >&2
  exit 1
fi
ip=${endpoint%:*}
port=${endpoint##*:}
interface=$(/sbin/ifconfig | awk -v ip="$ip" '/^[a-z]/ {sub(/:$/, "", $1); dev=$1} $1=="inet" && $2==ip {print dev; exit}')
if [[ -z "$interface" ]]; then
  echo "Could not locate the interface for $ip." >&2
  exit 1
fi
filter="host $ip and tcp port $port and (tcp[tcpflags] & (tcp-syn|tcp-rst) != 0)"
echo "Watching Xfer $endpoint on $interface."
echo "After tcpdump starts, scan the code once. Stop with Ctrl+C."
if [[ "${1:-}" == "--dry-run" ]]; then
  echo "$filter"
  exit 0
fi
exec /usr/bin/sudo /usr/sbin/tcpdump -i "$interface" -p -nn -l -s 96 "$filter"
