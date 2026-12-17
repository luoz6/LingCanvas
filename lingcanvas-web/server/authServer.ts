import { createPrivateKey } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { createServer } from 'node:http'
import { createAuthMiddleware } from './authMiddleware.ts'

const channelCode = process.env.LINGCANVAS_CHANNEL_CODE?.trim() ?? ''
const gatewayTarget = new URL(process.env.LINGCANVAS_GATEWAY_URL ?? 'http://gateway:6085')
const keyFile = process.env.LINGCANVAS_SIGN_PRIVATE_KEY_PATH ?? '/run/secrets/web-channel.pem'
if (!/^[a-zA-Z0-9_-]{1,50}$/.test(channelCode) || !['http:', 'https:'].includes(gatewayTarget.protocol)
    || gatewayTarget.username || gatewayTarget.password || gatewayTarget.pathname !== '/' || gatewayTarget.search || gatewayTarget.hash) {
  throw new Error('Invalid auth service configuration')
}
const privateKeyPem = createPrivateKey(readFileSync(keyFile))
if (privateKeyPem.asymmetricKeyType !== 'rsa' || (privateKeyPem.asymmetricKeyDetails?.modulusLength ?? 0) < 2048) {
  throw new Error('Auth service requires a 2048-bit or larger RSA private key')
}

const auth = createAuthMiddleware(() => ({ channelCode, privateKeyPem, gatewayTarget: gatewayTarget.origin }))
const server = createServer({ headersTimeout: 5000, requestTimeout: 20000 }, (req, res) => {
  if (req.method === 'GET' && req.url === '/healthz') {
    res.writeHead(200, { 'Content-Type': 'text/plain', 'Cache-Control': 'no-store' }).end('ok')
    return
  }
  void auth(req, res, () => {
    res.writeHead(404, { 'Cache-Control': 'no-store' }).end()
  })
})
server.listen(8080, '0.0.0.0')
process.once('SIGTERM', () => server.close())
