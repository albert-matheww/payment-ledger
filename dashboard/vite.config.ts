import react from '@vitejs/plugin-react'
import { defineConfig } from 'vite'

// In development the API runs separately on port 8080; Vite forwards to it.
// In the Docker image Spring Boot serves the built files itself.
const api = 'http://localhost:8080'

export default defineConfig({
  plugins: [react()],
  server: {
    proxy: { '/v1': api, '/admin': api, '/mock-gateway': api, '/hooks': api },
  },
})
