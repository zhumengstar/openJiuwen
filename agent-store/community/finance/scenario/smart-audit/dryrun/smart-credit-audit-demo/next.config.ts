import type { NextConfig } from "next";

const nextConfig: NextConfig = {
  // 保留生产环境的 console.log（用于调试）
  logging: {
    fetches: {
      fullUrl: true,
    },
  },
  // 禁用生产环境下移除 console.log 的优化
  compiler: {
    removeConsole: process.env.NODE_ENV === 'production' ? false : undefined,
  },
};

export default nextConfig;
