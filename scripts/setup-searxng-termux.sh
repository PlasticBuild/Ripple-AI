#!/data/data/com.termux/files/usr/bin/bash
# Optional companion server; no server or Python runtime is bundled in Ripple.
set -euo pipefail

if [[ ${PREFIX:-} != /data/data/com.termux/files/usr ]]; then
  echo 'Run this script in the official Termux app on the Android phone.' >&2
  exit 1
fi

case ${1:-} in
  install)
    pkg update -y
    pkg install -y python proot
    # Keep Python tooling separate from other Termux projects.
    python -m venv "$HOME/.ripple-searxng-tools"
    "$HOME/.ripple-searxng-tools/bin/pip" install 'proot-distro==5.9.0'
    pd="$HOME/.ripple-searxng-tools/bin/proot-distro"
    if "$pd" login --isolated ripple-searxng -- /bin/true 2>/dev/null; then
      echo 'ripple-searxng already exists. No files were replaced. Use start or check.' >&2
      exit 1
    fi
    "$pd" install ubuntu:24.04 --name ripple-searxng
    "$pd" login --isolated ripple-searxng -- /bin/bash -s <<'LINUX'
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y --no-install-recommends ca-certificates git python3 python3-venv
install -d -m 700 /opt/ripple-searxng
cd /opt/ripple-searxng
git init source
git -C source remote add origin https://github.com/searxng/searxng.git
git -C source fetch --depth 1 origin 6671d89bede8c9fc108b17bb98916170f5657650
git -C source checkout --detach FETCH_HEAD
test "$(git -C source rev-parse HEAD)" = 6671d89bede8c9fc108b17bb98916170f5657650
python3 -m venv .venv
.venv/bin/python - <<'PY'
from pathlib import Path
import secrets
p = Path('/opt/ripple-searxng/settings.yml')
p.write_text('''use_default_settings:
  engines:
    keep_only: [brave, duckduckgo, google]
general:
  debug: false
  enable_metrics: false
server:
  bind_address: "127.0.0.1"
  port: 8888
  secret_key: "''' + secrets.token_hex(32) + '''"
  limiter: false
  image_proxy: false
search:
  formats: [html, json]
  autocomplete: ""
outgoing:
  request_timeout: 5.0
  max_request_timeout: 5.0
  pool_connections: 6
engines:
  - name: brave
    disabled: false
  - name: duckduckgo
    disabled: false
  - name: google
    disabled: false
''', encoding='utf-8')
p.chmod(0o600)
PY
export SEARXNG_SETTINGS_PATH=/opt/ripple-searxng/settings.yml
.venv/bin/pip install setuptools wheel
.venv/bin/pip install -r source/requirements.txt
cd source
../.venv/bin/pip install --no-deps --no-build-isolation . 'waitress==3.0.2'
cd ..
cat > serve.py <<'PY'
import logging
import os
os.environ['SEARXNG_SETTINGS_PATH'] = '/opt/ripple-searxng/settings.yml'
# No HTTP access log or persistent query log. Engine errors omit detailed payloads.
logging.disable(logging.CRITICAL)
from searx.webapp import app
from waitress import serve
serve(app, host='127.0.0.1', port=8888, threads=2, channel_timeout=10,
      connection_limit=16, backlog=16, max_request_header_size=16 * 1024,
      max_request_body_size=16 * 1024)
PY
chmod 600 serve.py
apt-get clean
echo 'Installed. The server is stopped. Use the start command when you need it.'
LINUX
    ;;
  start)
    echo 'Starting on this phone at http://127.0.0.1:8888. Ctrl+C stops it.'
    exec "$HOME/.ripple-searxng-tools/bin/proot-distro" login --isolated ripple-searxng -- \
      /opt/ripple-searxng/.venv/bin/python /opt/ripple-searxng/serve.py
    ;;
  check)
    # A synthetic query only; never read Ripple chat or uploads.
    exec python - <<'PY'
import json
import time
import urllib.request
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
url = 'http://127.0.0.1:8888/search?q=SearXNG+documentation&format=json'
deadline = time.monotonic() + 8
with opener.open(urllib.request.Request(url, headers={'Accept': 'application/json'}), timeout=3) as response:
    chunks = []
    total = 0
    while True:
        if time.monotonic() > deadline:
            raise TimeoutError('SearXNG check exceeded 8 seconds')
        chunk = response.read1(4096)
        if not chunk:
            break
        total += len(chunk)
        if total > 1024 * 1024:
            raise ValueError('SearXNG check response exceeded 1 MiB')
        chunks.append(chunk)
    data = json.loads(b''.join(chunks))
assert isinstance(data.get('results'), list), 'No JSON results array'
print('SearXNG JSON API responded; result count:', len(data['results']))
if not data['results']:
    print('Server works but no upstream results returned. Check network/engine availability.')
PY
    ;;
  *)
    echo "Usage: bash $0 {install|start|check}" >&2
    exit 2
    ;;
esac
