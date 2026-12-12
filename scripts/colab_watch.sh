#!/data/data/com.termux/files/usr/bin/bash
set -e
TMP="${TMPDIR:-/data/data/com.termux/files/usr/tmp}"
cat > "$TMP/colab_watch.py" <<'PY'
import subprocess
subprocess.run(['bash','-lc', """
echo '==processes=='
pgrep -af duckapi | wc -l | xargs echo duckapi_count=
pgrep -af cloudflared | wc -l | xargs echo cloudflared_count=
echo '==url=='
grep -o 'https://[-a-z0-9]*trycloudflare.com' /content/cf.log | tail -1
"""])
PY
colab exec --session duckai --file "$TMP/colab_watch.py" --timeout 30
