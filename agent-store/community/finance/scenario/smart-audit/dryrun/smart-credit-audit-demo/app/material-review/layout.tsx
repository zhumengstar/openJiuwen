import type { Metadata } from "next";

export const metadata: Metadata = {
  title: "材料录入审核 - 智能信贷审核系统",
  description: "材料录入审核 - 智能信贷审核演示系统",
};

/**
 * Material Review Layout
 *
 * This layout is specific to the material review page.
 * It bypasses the global sidebar to allow full-width three-column layout.
 * The parent layout (app/layout.tsx) still provides Header, but we remove
 * the left margin (ml-64) that is normally applied.
 */
export default function MaterialReviewLayout({
  children,
}: Readonly<{
  children: React.ReactNode;
}>) {
  return children;
}
