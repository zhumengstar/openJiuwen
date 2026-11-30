# Visual Regression Testing - Quick Reference

## Quick Start

### 1. Generate Baseline Snapshots (First Time)

**Linux/macOS:**
```bash
./scripts/visual-regression.sh generate
```

**Windows:**
```cmd
scripts\visual-regression.bat generate
```

**Direct Command:**
```bash
npx playwright test e2e/homepage-visual-regression.spec.ts --update-snapshots --project=chromium
```

### 2. Run Visual Regression Tests

**Linux/macOS:**
```bash
./scripts/visual-regression.sh run
```

**Windows:**
```cmd
scripts\visual-regression.bat run
```

**Direct Command:**
```bash
npx playwright test e2e/homepage-visual-regression.spec.ts --project=chromium
```

### 3. Debug with UI Mode

**Linux/macOS:**
```bash
./scripts/visual-regression.sh ui
```

**Windows:**
```cmd
scripts\visual-regression.bat ui
```

**Direct Command:**
```bash
npx playwright test e2e/homepage-visual-regression.spec.ts --ui
```

## Test Coverage

- ✅ **25 Visual Tests** covering:
  - 9 Multi-breakpoint snapshots (desktop, tablet, mobile + 6 additional)
  - 8 Component snapshots (sections, cards, badges)
  - 4 Interaction state snapshots (hover effects)
  - 2 Dark mode snapshots
  - 2 Scroll position snapshots

## Available Commands

```bash
# Test desktop layouts only
./scripts/visual-regression.sh desktop

# Test mobile layouts only
./scripts/visual-regression.sh mobile

# Test hover effects only
./scripts/visual-regression.sh hover

# Test dark mode only
./scripts/visual-regression.sh dark

# View test report
./scripts/visual-regression.sh report

# Show help
./scripts/visual-regression.sh help
```

## Documentation

- **Test File**: [e2e/homepage-visual-regression.spec.ts](e2e/homepage-visual-regression.spec.ts)
- **验证报告**: 根目录 `VERIFICATION_REPORT.md`

## Snapshot Location

```
e2e/homepage-visual-regression.spec.ts-snapshots/chromium/
├── homepage-desktop-1440x900.png
├── homepage-tablet-768x1024.png
├── homepage-mobile-375x812.png
├── highlight-card-*.png
└── ... (25 snapshots total)
```

## Common Issues

### Snapshots don't match
1. Check if design changes are expected
2. If expected: `./scripts/visual-regression.sh generate`
3. If not expected: fix the code

### Tests are flaky
- Ensure animations are disabled (`animations: 'disabled'`)
- Add proper wait strategies (`waitForLoadState`, `waitForTimeout`)
- Check font rendering consistency

### CI/CD failures
- Use Docker for consistent environment
- Install required fonts
- Consider separate snapshots for CI

---

**Created**: 2026-01-28
**Status**: ✅ Ready for use
**Total Tests**: 25
**Total Snapshots**: 25
