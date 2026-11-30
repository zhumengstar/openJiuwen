/**
 * Common selectors for E2E tests
 */

export const selectors = {
  // Layout selectors
  layout: {
    header: 'header',
    sidebar: 'aside',
    main: 'main',
  },

  // Header elements
  header: {
    logo: 'header a[href="/"]',
    title: 'header h1',
    userDropdown: 'header button[aria-label="用户菜单"]',
    userAvatar: 'header button[aria-label="用户菜单"] img',
    userName: 'header button[aria-label="用户菜单"] span',
  },

  // Role switcher
  roleSwitcher: {
    trigger: 'text=切换角色',
    menu: '[role="menu"]',
    customerManager: 'text=客户经理 - MJU',
    reviewSpecialist: 'text=录审专员 - RFV',
    approvalExpert: 'text=审批专家 - YHN',
    businessExpert: 'text=业务专家 - 员工甲',
  },

  // Stat cards
  statCard: {
    container: '[data-testid="stat-card"]',
    icon: '[data-testid="stat-card-icon"]',
    label: '[data-testid="stat-card-label"]',
    value: '[data-testid="stat-card-value"]',
    trend: '[data-testid="stat-card-trend"]',
  },

  // Table elements
  table: {
    container: 'table',
    header: 'thead',
    headerRow: 'thead tr',
    headerCell: 'thead th',
    body: 'tbody',
    row: 'tbody tr',
    cell: 'tbody td',
    actionButton: 'tbody td button',
  },

  // Pagination
  pagination: {
    container: '[data-testid="pagination"]',
    prevButton: '[data-testid="pagination-prev"]',
    nextButton: '[data-testid="pagination-next"]',
    pageInfo: '[data-testid="pagination-info"]',
  },
};
