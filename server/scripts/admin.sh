#!/usr/bin/env bash
# Runs an administration command of the API, inside its container.
#
# Usage: admin.sh devices              list enrolled devices
#        admin.sh revoke <device-id>   refuse a device from now on
#        admin.sh alerts               the newest alerts, and whether each was pushed
#        admin.sh test-alert           raise a test alert, to check that pushes arrive
#        admin.sh failures             counts of refused requests
#        admin.sh purge                delete data past its retention period now
#        admin.sh pin                  the server certificate's pin and fingerprints
#
# To enroll a phone, use enroll.sh.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
exec docker compose exec -T api homeshield-api admin "$@"
