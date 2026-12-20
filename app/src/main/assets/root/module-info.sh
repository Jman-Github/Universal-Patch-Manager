# Shared by Manager and the generated boot service. Only update UPM's own module.
update_module_info() (
  module=$1
  package=$2
  case "$3" in
    1) method='NoMount redirect' ;;
    0) method='bind mount' ;;
    *) return 1 ;;
  esac
  prop="$module/module.prop"
  [ -d "$module" ] && [ ! -L "$module" ] && [ -f "$prop" ] && [ ! -L "$prop" ] || return 1
  ids="$(grep '^id=' "$prop")" || return 1
  [ "$ids" = "id=$package-revanced" ] || return 1
  author='author=Universal Patch Manager'
  description="description=Last verified by UPM: $method"
  if [ "$(grep '^author=' "$prop")" = "$author" ] &&
     [ "$(grep '^description=' "$prop")" = "$description" ]; then return 0; fi
  next="$(mktemp "$prop.XXXXXX")" || return 1
  trap 'rm -f "$next"' EXIT
  awk -v author="$author" -v description="$description" '
    !/^(author|description)=/ { print }
    END { print author; print description }
  ' "$prop" >"$next" &&
    chmod 644 "$next" && mv -f "$next" "$prop"
)
