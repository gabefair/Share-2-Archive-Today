#!/usr/bin/env bash
# Adds a ~21.2 GiB swap file on / so total swap ≈ 30 GiB with the existing
# 8.8 GiB partition. Safe order: create and enable new swap before touching old.
set -euo pipefail

SWAPFILE=/swapfile
SWAPFILE_MIB=21709   # 8.8 GiB partition + this file ≈ 30 GiB total
MARKER='# Extra swap file (~30 GiB total with existing swap partition)'

if [[ "$(id -u)" -ne 0 ]]; then
  echo "Run: sudo $0"
  exit 1
fi

if ! swapon --show | grep -q '^'"$SWAPFILE"' '; then
  if [[ ! -f "$SWAPFILE" ]]; then
    echo "Allocating ${SWAPFILE_MIB} MiB at $SWAPFILE ..."
    fallocate -l "${SWAPFILE_MIB}M" "$SWAPFILE"
    chmod 600 "$SWAPFILE"
    mkswap "$SWAPFILE"
  fi
  echo "Enabling $SWAPFILE ..."
  swapon -p 10 "$SWAPFILE"
else
  echo "$SWAPFILE is already active."
fi

CONF=/etc/nixos/configuration.nix
if ! grep -q "$MARKER" "$CONF"; then
  echo "Updating $CONF ..."
  tmp="$(mktemp)"
  awk -v marker="$MARKER" '
    /hardware\.enableAllFirmware = true;/ {
      print
      print ""
      print "  " marker
      print "  swapDevices = lib.mkForce ["
      print "    { device = \"/dev/disk/by-uuid/6a184b86-ea5a-4e3b-8e65-24f0c902412a\"; }"
      print "    {"
      print "      device = \"/swapfile\";"
      print "      size = 21709;"
      print "      priority = 10;"
      print "    }"
      print "  ];"
      next
    }
    { print }
  ' "$CONF" > "$tmp"
  cp "$CONF" "$CONF.bak-before-30gb-swap"
  mv "$tmp" "$CONF"
  echo "Backup: $CONF.bak-before-30gb-swap"
else
  echo "NixOS swap config already present in $CONF"
fi

echo "Rebuilding NixOS (activates swap on future boots) ..."
nixos-rebuild switch

echo ""
swapon --show
free -h
