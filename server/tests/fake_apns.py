"""Фальшивый APNs для тестов: записывает каждый push в файл построчно."""
import json, sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["content-length"])))
        with open(sys.argv[1], "a") as f:
            f.write(json.dumps({"path": self.path, "topic": self.headers["apns-topic"], "type": self.headers["apns-push-type"], "body": body}, ensure_ascii=False) + "\n")
        self.send_response(200)
        self.send_header("content-length", "0")
        self.end_headers()
    def log_message(self, *_): pass

ThreadingHTTPServer(("0.0.0.0", 9090), Handler).serve_forever()
