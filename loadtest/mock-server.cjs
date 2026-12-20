// P1 驱动自检用最小 HTTP 服务：node loadtest/mock-server.cjs
const http = require('node:http');
http.createServer((req, res) => {
    res.writeHead(200, { 'Content-Type': 'application/json', 'Connection': 'keep-alive' });
    res.end('{"code":0}');
}).listen(18081, '0.0.0.0', () => console.log('mock listening on 18081'));
