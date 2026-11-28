interface RelaySecrets {
  PAIRING_BOOTSTRAP_SECRET: string;
  PAIRING_CREDENTIAL_SECRET: string;
  FIREBASE_PROJECT_ID: string;
  FIREBASE_CLIENT_EMAIL: string;
  FIREBASE_PRIVATE_KEY: string;
}

interface Env extends RelaySecrets {}

declare namespace Cloudflare {
  interface Env extends RelaySecrets {}
}
