#!/bin/bash
# Written by Arin (owner's request, 2026-12-04). Heals apt after packages were forced in the wrong way:
#  - packages for another processor (e.g. amd64 PC packages on an ARM phone) — they can never run here;
#  - package lists from another Ubuntu/Debian release than this Linux (they offer packages whose libraries this
#    release doesn't have: "Depends: libtbb12 (>= 2022.1.0) but 2021.11.0 is to be installed").
# Quiet and quick when nothing is wrong. Never forces a package in.
export DEBIAN_FRONTEND=noninteractive
ARCH=$(dpkg --print-architecture 2>/dev/null) || exit 0
CODE=$(. /etc/os-release 2>/dev/null; echo "$VERSION_CODENAME")
changed=0
# 1. Package lists from another release of Ubuntu/Debian: set aside (kept in /root/.arin/apt-set-aside to restore).
if [ -n "$CODE" ]; then
  for f in /etc/apt/sources.list /etc/apt/sources.list.d/*.list /etc/apt/sources.list.d/*.sources; do
    [ -f "$f" ] || continue
    grep -qiE 'ubuntu\.com|debian\.org|ports\.ubuntu' "$f" || continue
    other=$(grep -vE '^\s*#' "$f" | grep -oE '^(deb(-src)?\s+(\[[^]]*\]\s+)?\S+\s+\S+|Suites:.*)' | awk '{print $NF}' | sed 's/^Suites://' | tr ' ' '\n' \
      | grep -vE "^($CODE)(-updates|-security|-backports|-proposed)?$|^$" | head -1)
    if [ -n "$other" ]; then
      mkdir -p /root/.arin/apt-set-aside
      if [ "$f" = /etc/apt/sources.list ]; then
        cp "$f" /root/.arin/apt-set-aside/sources.list.bak
        grep -vE "^\s*deb(-src)?\s+(\[[^]]*\]\s+)?\S+\s+$other\b" "$f" > "$f.tmp" && mv "$f.tmp" "$f"
      else
        mv "$f" "/root/.arin/apt-set-aside/$(basename "$f")"
      fi
      echo "Set aside package lists from another release ($other) — this Linux is $CODE."
      changed=1
    fi
  done
fi
# 2. Packages for another processor type: remove them and that processor's package lists.
FOREIGN=$(dpkg --print-foreign-architectures 2>/dev/null | grep -v '^i386$' | tr '\n' ' ')
BAD=$(dpkg-query -W -f='${Package}:${Architecture}\n' 2>/dev/null | grep -vE ":($ARCH|all)$" | grep -vE ':i386$' | tr '\n' ' ')
if [ -n "$BAD" ]; then
  echo "Removing packages built for another processor (this phone is $ARCH):$BAD"
  dpkg --purge --force-depends $BAD 2>&1 | tail -2
  changed=1
fi
for a in $FOREIGN; do [ "$a" != "$ARCH" ] && dpkg --remove-architecture "$a" 2>/dev/null && changed=1; done
# 3. Then let apt put back anything a forced install left half-done.
if [ "$changed" = 1 ] || ! apt-get check >/dev/null 2>&1; then
  apt-get update -qq >/dev/null 2>&1
  dpkg --configure -a >/dev/null 2>&1
  apt-get -f install -y -qq 2>&1 | tail -2
  # Packages that came from the set-aside lists and no longer fit: back to this release's own versions.
  apt-get check >/dev/null 2>&1 || apt-get dist-upgrade -y -qq --allow-downgrades 2>&1 | tail -2
  apt-get check >/dev/null 2>&1 && echo "apt is healthy again."
fi
exit 0
