# LunaChatWebhook から届いたチャットを表示するだけのテスト用受信サーバー
#   python tools/receiver.py   →  http://127.0.0.1:8261/chat で待ち受け
import json
from http.server import BaseHTTPRequestHandler, HTTPServer


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        data = json.loads(body.decode("utf-8"))
        ch = data.get("channel") or "-"
        tags = ("(個人)" if data.get("personal") else "") + ("(止められた)" if data.get("cancelled") else "")
        print(f"[{data.get('server')}] #{ch}{tags} {data.get('player')}: {data.get('message')}", flush=True)
        self.send_response(204)
        self.end_headers()

    def log_message(self, *args):
        pass


print("LunaChatWebhook 受信待ち: http://127.0.0.1:8261/chat", flush=True)
HTTPServer(("127.0.0.1", 8261), Handler).serve_forever()
