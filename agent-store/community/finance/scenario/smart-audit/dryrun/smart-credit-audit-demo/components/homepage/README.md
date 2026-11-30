# Homepage Components

React components for the homepage following `design-system/pages/homepage.md` specification.

## Components

### NavigationHeader
Top navigation bar with logo, system name, help link, and role switcher.

**Usage:**
```tsx
import { NavigationHeader } from '@/components/homepage'

<NavigationHeader />
```

### TitleSection
Main title, subtitle, and tab filter for system types.

**Props:**
- `activeTab: string` - Currently active tab ID
- `onTabChange: (tabId: string) => void` - Tab change handler

**Usage:**
```tsx
import { TitleSection } from '@/components/homepage'

<TitleSection activeTab="all" onTabChange={setActiveTab} />
```

### FlowHighlights
T-shaped layout displaying 4 key process highlights with arrows.

**Usage:**
```tsx
import { FlowHighlights } from '@/components/homepage'

<FlowHighlights />
```

### SystemCard
Individual system card with icon, title, description, and action button.

**Props:** See `SystemCardProps` interface in `system-card.tsx`

**Usage:**
```tsx
import { SystemCard } from '@/components/homepage'

<SystemCard
  id="customer-manager"
  title="客户经理工作台"
  systemType="前台系统"
  // ... other props
/>
```

### SystemCards
Container component that renders filtered system cards based on active tab.

**Props:**
- `activeTab: string` - Currently active tab ID for filtering

**Usage:**
```tsx
import { SystemCards } from '@/components/homepage'

<SystemCards activeTab="frontend" />
```

## Testing

### Unit Tests
```bash
npm run test -- components/homepage
```

### E2E Tests
```bash
npm run test:e2e -- homepage.spec.ts
```

### Visual Regression
```bash
npm run test:e2e -- homepage-visual.spec.ts
```

## Design Specification

All components strictly follow `design-system/pages/homepage.md` including:
- Exact Tailwind CSS classes
- Color schemes from design system
- Responsive breakpoints (mobile/tablet/desktop)
- Accessibility (ARIA labels, keyboard navigation)
- WCAG AA color contrast compliance
