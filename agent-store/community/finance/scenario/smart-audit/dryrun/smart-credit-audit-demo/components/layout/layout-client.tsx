'use client'

import { usePathname } from "next/navigation";
import { Header } from "@/components/layout/header";
import { Toaster } from "@/components/ui/toaster";
import { NotificationToast } from "@/components/notification/notification-toast";

// 页面标题映射
const pageTitles: Record<string, string> = {
  '/new-application': '新建贷款申请',
  '/material-upload': '材料上传录入',
  '/material-review': '材料审核',
  '/credit-approval': '信贷审批',
  '/rule-configuration': '规则配置',
  '/review': '审核管理',
  '/approval': '审批管理',
  '/rules': '规则管理',
  '/upload': '上传管理',
}

// 根据路径获取页面标题
function getPageTitle(pathname: string | null): string | undefined {
  if (!pathname) return undefined

  // 精确匹配
  if (pageTitles[pathname]) {
    return pageTitles[pathname]
  }

  // 前缀匹配（处理动态路由如 /material-review/[id]）
  for (const [path, title] of Object.entries(pageTitles)) {
    if (pathname.startsWith(path + '/') || pathname.startsWith(path)) {
      return title
    }
  }

  return undefined
}

export function LayoutClient({
  children,
}: {
  children: React.ReactNode;
}) {
  const pathname = usePathname();

  // Check if current page is homepage (no header/padding)
  const isHomepage = pathname === '/';
  // Check if current page is full-width mode
  const isFullWidthPage = pathname?.startsWith('/material-review') ||
                          pathname?.startsWith('/material-upload') ||
                          pathname?.startsWith('/credit-approval') ||
                          pathname?.startsWith('/rule-configuration') ||
                          pathname === '/new-application';

  const pageTitle = getPageTitle(pathname);

  return (
    <>
      {!isHomepage && <Header title={pageTitle} />}
      <main className={isHomepage ? "" : isFullWidthPage ? "" : "p-6"}>
        {children}
      </main>
      <Toaster />
      <NotificationToast />
    </>
  );
}
