#!/bin/sh
# Homedroid: proot cannot change capabilities or users, so run the command as the current user.
# The image's own setpriv is kept beside this shim; it is used whenever it works under proot.
real="$0.homedroid-real"
if [ -x "$real" ] && "$real" --reuid 0 --regid 0 --clear-groups true >/dev/null 2>&1; then
  exec "$real" "$@"
fi
while [ $# -gt 0 ]; do
  case "$1" in
    --) shift; break ;;
    --reuid|--regid|--ruid|--euid|--rgid|--egid|--groups|--inh-caps|--ambient-caps|--bounding-set|--securebits|--pdeathsig|--selinux-label|--apparmor-profile|--landlock-access|--landlock-rule) shift 2 || exit 1 ;;
    -*) shift ;;
    *) break ;;
  esac
done
exec "$@"
