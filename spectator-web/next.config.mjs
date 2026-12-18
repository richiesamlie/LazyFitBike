/** @type {import('next').NextConfig} */
const nextConfig = {
  reactStrictMode: true,
  poweredByHeader: false,
  headers: async () => [
    {
      source: "/api/:path*",
      headers: [
        { key: "Access-Control-Allow-Origin", value: "*" },
        { key: "Access-Control-Allow-Methods", value: "GET,POST,OPTIONS" },
        {
          key: "Access-Control-Allow-Headers",
          value: "Content-Type, Authorization, User-Agent, X-LazyFit-Device"
        }
      ]
    }
  ]
};

export default nextConfig;
