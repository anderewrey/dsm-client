#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 anderewrey
# SPDX-License-Identifier: LGPL-3.0-or-later

# Fails if a tracked source file does not say its author and licence in its first lines.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
missing=0
while IFS= read -r file; do
    start="$(head -n 3 "$file")"
    if ! grep -qE '^(//|#) SPDX-FileCopyrightText: [0-9]{4} ' <<< "$start" ||
        ! grep -qE '^(//|#) SPDX-License-Identifier: LGPL-3\.0-or-later$' <<< "$start"; then
        echo "no SPDX header: $file"
        missing=1
    fi
done < <(git ls-files '*.rs' '*.kt' '*.kts' '*.swift' '*.py' '*.sh')
exit "$missing"
