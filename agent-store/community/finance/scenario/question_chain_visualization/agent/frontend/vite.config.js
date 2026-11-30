import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig(({ mode }) => {
    const env = loadEnv(mode, process.cwd(), '');
    // 后端仅监听 IPv4(0.0.0.0)，固定使用 127.0.0.1 避免 localhost 解析到 ::1
    const apiTarget = env.VITE_API_TARGET || 'http://127.0.0.1:8000';

    return {
        plugins: [react()],
        server: {
            host: true,
            port: 5173,
            proxy: {
                '/api': {
                    target: apiTarget,
                    changeOrigin: true,
                },
            },
        },
    };
});
