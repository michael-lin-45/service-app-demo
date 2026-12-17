/// <reference types="vite/client" />

interface ImportMetaEnv {
  readonly VITE_BACKEND_HOST: string
  readonly VITE_BACKEND_PORT: string
  readonly VITE_API_PATH: string
  readonly VITE_P10_FIXTURE_CATALOG?: string
}

interface ImportMeta {
  readonly env: ImportMetaEnv
}
