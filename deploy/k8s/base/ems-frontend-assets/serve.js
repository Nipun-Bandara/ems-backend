// Static server for /_next/static (deploy/k8s/base/ems-frontend-assets). Serves files under
// /assets/_next/static only, GET and HEAD, immutable caching for hits, gzip for text types.
// The ?dpl= deployment id on asset URLs is ignored: the files of both builds are here.
"use strict";
const http = require("http");
const fs = require("fs");
const path = require("path");
const zlib = require("zlib");

const ROOT = path.resolve("/assets/_next/static");
const TYPES = {
  ".js": "application/javascript; charset=utf-8", ".mjs": "application/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8", ".json": "application/json", ".map": "application/json",
  ".txt": "text/plain; charset=utf-8", ".svg": "image/svg+xml", ".png": "image/png", ".jpg": "image/jpeg",
  ".jpeg": "image/jpeg", ".gif": "image/gif", ".webp": "image/webp", ".avif": "image/avif", ".ico": "image/x-icon",
  ".woff": "font/woff", ".woff2": "font/woff2", ".ttf": "font/ttf", ".otf": "font/otf", ".wasm": "application/wasm",
};
const TEXT = new Set([".js", ".mjs", ".css", ".json", ".map", ".txt", ".svg"]);

function notFound(res) {
  res.writeHead(404, { "content-type": "text/plain; charset=utf-8", "cache-control": "no-store" });
  res.end("not found\n");
}

const server = http.createServer((req, res) => {
  let pathname;
  try {
    pathname = decodeURIComponent(new URL(req.url, "http://assets").pathname);
  } catch {
    res.writeHead(400); return res.end();
  }
  if (pathname === "/healthz") {
    res.writeHead(200, { "content-type": "text/plain; charset=utf-8", "cache-control": "no-store" });
    return res.end("ok\n");
  }
  if (req.method !== "GET" && req.method !== "HEAD") {
    res.writeHead(405, { allow: "GET, HEAD" }); return res.end();
  }
  if (!pathname.startsWith("/_next/static/") || pathname.includes("\0")) return notFound(res);
  const file = path.resolve(ROOT, "." + pathname.slice("/_next/static".length));
  if (!file.startsWith(ROOT + path.sep)) return notFound(res);
  fs.stat(file, (err, st) => {
    if (err || !st.isFile()) return notFound(res);
    const ext = path.extname(file).toLowerCase();
    const headers = {
      "content-type": TYPES[ext] || "application/octet-stream",
      "cache-control": "public, max-age=31536000, immutable",
      "x-content-type-options": "nosniff",
      vary: "Accept-Encoding",
    };
    const gzip = TEXT.has(ext) && /\bgzip\b/.test(req.headers["accept-encoding"] || "");
    if (gzip) headers["content-encoding"] = "gzip"; else headers["content-length"] = st.size;
    res.writeHead(200, headers);
    if (req.method === "HEAD") return res.end();
    const stream = fs.createReadStream(file);
    stream.on("error", () => res.destroy());
    (gzip ? stream.pipe(zlib.createGzip()) : stream).pipe(res);
  });
});
server.keepAliveTimeout = 65000;
server.listen(Number(process.env.PORT || 3000), "0.0.0.0");
process.on("SIGTERM", () => server.close(() => process.exit(0)));
