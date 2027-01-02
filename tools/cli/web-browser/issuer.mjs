// A stand-in for the identity provider of tools/cli/check-generated-screens.sh. LOCAL USE AND CI ONLY: it signs any token it is asked for.
//   node issuer.mjs serve <key file> <port>                      the discovery document and the keys on http://127.0.0.1:<port>; makes the key file when there is none
//   node issuer.mjs token <key file> <port> <subject> <e-mail>   a token of that person, with a verified address, for the audience "shop", valid for one hour
import { createPrivateKey, createPublicKey, createSign, generateKeyPairSync } from "node:crypto";
import { existsSync, readFileSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";

const [command, keyFile, port, subject, email] = process.argv.slice(2);
const issuer = `http://127.0.0.1:${port}`;
if (!existsSync(keyFile)) {
  const { privateKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
  writeFileSync(keyFile, privateKey.export({ type: "pkcs8", format: "pem" }), { mode: 0o600 });
}
const key = createPrivateKey(readFileSync(keyFile));
const encode = (value) => Buffer.from(JSON.stringify(value)).toString("base64url");

if (command === "token") {
  const now = Math.floor(Date.now() / 1000);
  const body = `${encode({ alg: "RS256", typ: "JWT", kid: "check" })}.${encode({ iss: issuer, aud: "shop", sub: subject, email, email_verified: true, name: subject, iat: now, exp: now + 3600 })}`;
  process.stdout.write(`${body}.${createSign("RSA-SHA256").update(body).sign(key).toString("base64url")}\n`);
} else {
  const jwk = { ...createPublicKey(key).export({ format: "jwk" }), kid: "check", use: "sig", alg: "RS256" };
  createServer((request, response) => {
    const answer = request.url === "/.well-known/openid-configuration" ? { issuer, jwks_uri: `${issuer}/jwks` } : request.url === "/jwks" ? { keys: [jwk] } : undefined;
    response.writeHead(answer === undefined ? 404 : 200, { "content-type": "application/json" });
    response.end(JSON.stringify(answer ?? {}));
  }).listen(Number(port), "127.0.0.1");
}
