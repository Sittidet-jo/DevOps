#!/usr/bin/env bash
# zip_scan_reports.sh
# Usage: zip_scan_reports.sh <output_zip_path>
# Exit codes: 0 = zip created, 1 = no files found, 2 = error

set -euo pipefail

ZIP_PATH="${1:?Usage: zip_scan_reports.sh <output_zip_path>}"

export PYENV_ROOT="/opt/pyenv"
export PATH="$PYENV_ROOT/bin:$PYENV_ROOT/shims:$PATH"
eval "$(pyenv init -)" 2>/dev/null || true

python3 - "$ZIP_PATH" <<'PYEOF'
import zipfile, os, sys

exts  = {'.json', '.pdf', '.docx', '.xlsx', '.txt', '.html', '.xml', '.sarif'}
dirs  = ['reports/gitleaks', 'reports/trivy', 'reports/sonarqube', 'reports/zap']
zname = sys.argv[1]

count = 0
try:
    with zipfile.ZipFile(zname, 'w', zipfile.ZIP_DEFLATED) as zf:
        for d in dirs:
            if not os.path.isdir(d):
                continue
            for root, _, files in os.walk(d):
                for f in files:
                    if os.path.splitext(f)[1].lower() in exts:
                        path = os.path.join(root, f)
                        zf.write(path)
                        count += 1
except Exception as e:
    print(f'[zip] ERROR: {e}', flush=True)
    sys.exit(2)

if count == 0:
    if os.path.exists(zname):
        os.remove(zname)
    print('[zip] No report files found.', flush=True)
    sys.exit(1)

size_kb = os.path.getsize(zname) // 1024
print(f'[zip] {count} files → {zname} ({size_kb} KB)', flush=True)
PYEOF
