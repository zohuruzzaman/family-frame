// Makes the family QR code: a PNG and a printable page. Usage: node make-qr.js <full private link> <out dir> [title]
const QR = require("qrcode"), fs = require("fs"), path = require("path");
const [link, out, title0] = process.argv.slice(2);
const title = String(title0 || "Family Frame").replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", "\"": "&quot;" })[c]);
if (!link || !out) { console.error("usage: node make-qr.js <link> <outdir>"); process.exit(1); }
fs.mkdirSync(out, { recursive: true });
(async () => {
  const png = path.join(out, "family-photos-qr.png");
  await QR.toFile(png, link, { errorCorrectionLevel: "M", margin: 2, width: 900 });
  const svg = await QR.toString(link, { type: "svg", errorCorrectionLevel: "M", margin: 2 });
  fs.writeFileSync(path.join(out, "family-photos-qr-print.html"), `<!DOCTYPE html><html><head><meta charset="utf-8">
<title>${title} QR</title><style>body{font-family:system-ui,sans-serif;text-align:center;color:#2b2622;margin:40px}
.qr{width:320px;margin:20px auto}h1{margin:0 0 6px}p{margin:4px 0;color:#5a5048}.warn{margin-top:24px;font-size:.9rem}</style></head>
<body><h1>${title}</h1><p>Scan to add photos to the TV or manage them.</p><div class="qr">${svg}</div>
<p class="warn">Keep this private: anyone with this code can add and remove photos.</p></body></html>`);
  console.log("wrote " + png);
})();
