// Synthetic pairing only; independent Watch-side wire implementation from crypto interoperability tests.
import { webcrypto } from "node:crypto";
import type { WireEnvelope } from "../../src/schemas.js";
const cryptoApi = webcrypto as Crypto;
const encoder = new TextEncoder();

export async function generateTestKeyPair(): Promise<{ publicKeyBase64: string; privateKeyBase64: string }> {
  const pair = await cryptoApi.subtle.generateKey(
    { name: "ECDH", namedCurve: "P-256" },
    true,
    ["deriveBits"],
  );
  if (!("publicKey" in pair)) throw new Error("Could not generate test key pair");
  const [publicKey, privateKey] = await Promise.all([
    cryptoApi.subtle.exportKey("spki", pair.publicKey),
    cryptoApi.subtle.exportKey("pkcs8", pair.privateKey),
  ]);
  return {
    publicKeyBase64: Buffer.from(publicKey).toString("base64"),
    privateKeyBase64: Buffer.from(privateKey).toString("base64"),
  };
}

export async function decryptAsWatch(
  pairId: string,
  privateKey: string,
  peerPublicKey: string,
  envelope: WireEnvelope,
): Promise<unknown> {
  const key = await sharedKey(pairId, privateKey, peerPublicKey);
  const plaintext = await cryptoApi.subtle.decrypt(
    {
      name: "AES-GCM",
      iv: bytes(envelope.nonce),
      additionalData: aad(envelope),
      tagLength: 128,
    },
    key,
    bytes(envelope.ciphertext),
  );
  return JSON.parse(new TextDecoder().decode(plaintext));
}

export async function encryptAsWatch(
  pairId: string,
  privateKey: string,
  peerPublicKey: string,
  payload: Record<string, unknown>,
  sentAt = Date.now(),
): Promise<WireEnvelope> {
  const envelope: WireEnvelope = {
    version: 1,
    messageId: "watch-message-1",
    sender: "watch",
    recipient: "bridge",
    sentAt,
    nonce: Buffer.from(cryptoApi.getRandomValues(new Uint8Array(12))).toString("base64"),
    ciphertext: "",
  };
  const ciphertext = await cryptoApi.subtle.encrypt(
    { name: "AES-GCM", iv: bytes(envelope.nonce), additionalData: aad(envelope), tagLength: 128 },
    await sharedKey(pairId, privateKey, peerPublicKey),
    encoder.encode(JSON.stringify(payload)),
  );
  envelope.ciphertext = Buffer.from(ciphertext).toString("base64");
  return envelope;
}

async function sharedKey(pairId: string, privateKey: string, publicKey: string): Promise<CryptoKey> {
  const own = await cryptoApi.subtle.importKey(
    "pkcs8",
    bytes(privateKey),
    { name: "ECDH", namedCurve: "P-256" },
    false,
    ["deriveBits"],
  );
  const peer = await cryptoApi.subtle.importKey(
    "spki",
    bytes(publicKey),
    { name: "ECDH", namedCurve: "P-256" },
    false,
    [],
  );
  const secret = await cryptoApi.subtle.deriveBits({ name: "ECDH", public: peer }, own, 256);
  const salt = await cryptoApi.subtle.digest("SHA-256", encoder.encode(`agentic-wear-v1:${pairId}`));
  const material = await cryptoApi.subtle.importKey("raw", secret, "HKDF", false, ["deriveKey"]);
  return cryptoApi.subtle.deriveKey(
    { name: "HKDF", hash: "SHA-256", salt, info: encoder.encode("relay-e2ee") },
    material,
    { name: "AES-GCM", length: 256 },
    false,
    ["encrypt", "decrypt"],
  );
}

function bytes(value: string): ArrayBuffer {
  return Uint8Array.from(Buffer.from(value, "base64")).buffer;
}

function aad(envelope: WireEnvelope): ArrayBuffer {
  return encoder.encode(
    `${envelope.version}|${envelope.messageId}|${envelope.sender}|${envelope.recipient}|${envelope.sentAt}`,
  ).buffer;
}
