// P1 驱动自检用最小 HTTP 服务：node loadtest/mock-server.cjs [port]
// 单进程 Node 事件循环约 5~6k req/s 饱和；高目标速率由 run-mock.ps1 起多进程分担。
const http = require('node:http');
const port = Number(process.argv[2] || process.env.PORT || 18081);
http.createServer((req, res) => {
    res.writeHead(200, { 'Content-Type': 'application/json', 'Connection': 'keep-alive' });
    res.end('{"code":0}');
}).listen(port, '0.0.0.0', () => console.log(`mock listening on ${port}`));