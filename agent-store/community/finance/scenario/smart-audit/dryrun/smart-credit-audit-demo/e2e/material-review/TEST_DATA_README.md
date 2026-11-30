# Material Review Test Data Index

This directory contains test data references and validation utilities for Material Review E2E tests.

## Files Overview

### 1. `test-data-index.ts`
**Purpose:** Central index of all test data paths used in material review tests.

**Exports:**
- `TEST_DATA_PATHS` - Absolute paths to test images and HTML files
- `TEST_CASE_METADATA` - Metadata about each test case
- Helper functions for accessing test data
- File validation utilities

**Usage Example:**
```typescript
import {
  TEST_DATA_PATHS,
  getTestCaseImages,
  validateTestDataExists
} from './test-data-index';

// Get bad case images
const badCaseImages = getTestCaseImages('badCase');

// Validate all files exist
const missingFiles = await validateTestDataExists();
if (missingFiles.length === 0) {
  console.log('All test data ready!');
}
```

### 2. `validate-test-data.mjs`
**Purpose:** Standalone validation script to verify test data file existence.

**Run Command:**
```bash
node e2e/material-review/validate-test-data.mjs
```

**Output:**
- Lists all test data files
- Checks existence with ✅/❌ indicators
- Exits with code 1 if any files are missing

## Test Data Structure

### Bad Case: 反光流水 (Reflective Bank Statement)
**Location:** `docs/展示材料/材料审核/流水/反光流水badcase/`

**Contents:**
- `反光流水第一页.jpg` (434 KB)
- `反光流水第二页.jpg` (424 KB)
- `反光流水第三页.jpg` (424 KB)
- `反光流水解析内容（包括源文件图片坐标）.html` (61 KB)

**Characteristics:**
- Images have reflective glare issues
- Simulates poor quality document uploads
- Used to test validation failure scenarios
- Expected to trigger quality issue warnings

**Associated Applicant:**
- Application ID: CR0000000002
- Name: 客户甲
- Bank: 示例银行A
- Account: 00000000****0000000

### Good Case: 正常流水 (Normal Bank Statement)
**Location:** `docs/展示材料/材料审核/流水/正常流水goodcase/`

**Contents:**
- `正常流水第一页.jpg` (372 KB)
- `正常流水第二页.jpg` (415 KB)
- `正常流水第三页.jpg` (425 KB)
- `正常流水解析页面（包含源文件图片的坐标）.html` (63 KB)

**Characteristics:**
- Clean, high-quality images
- Simulates ideal document uploads
- Used to test validation success scenarios
- Expected to pass all quality checks

**Associated Applicant:**
- Application ID: CR0000000002
- Name: 客户甲
- Bank: 示例银行A
- Account: 00000000****0000000

## Test Scenario Coverage

### 1. Material Preview Tests
**Files Used:** Both good case and bad case images

**Test Cases:**
- Image rendering in document preview panel
- Navigation between pages (1 → 2 → 3)
- Zoom in/out functionality
- Full-screen mode

### 2. OCR Results Parsing Tests
**Files Used:** HTML files with coordinates

**Test Cases:**
- Display parsed text content
- Highlight source coordinates on images
- Field extraction accuracy
- Data validation against expected values

### 3. Quality Validation Tests
**Files Used:** Bad case images

**Test Cases:**
- Detect reflective glare issues
- Flag low-quality images
- Generate validation warnings
- Trigger re-upload workflow

### 4. End-to-End Flow Tests
**Files Used:** All files

**Test Cases:**
- Upload → Parse → Validate → Approve (good case)
- Upload → Parse → Validate → Reject → Re-upload (bad case)
- Material completeness checks
- Audit trail generation

## Data Integrity Verification

### Automated Validation
Run before executing tests:
```bash
npm run validate:test-data
```

### Manual Verification Checklist
- [ ] All image files are JPG format
- [ ] All images are readable (not corrupted)
- [ ] HTML files contain valid markup
- [ ] HTML files reference correct image paths
- [ ] Applicant data matches across all files
- [ ] File sizes are within expected ranges

## Test Data Maintenance

### Adding New Test Cases
1. Create new directory under `docs/展示材料/材料审核/流水/`
2. Add images and HTML files
3. Update `test-data-index.ts`:
   ```typescript
   newCase: {
     images: ['path1', 'path2', 'path3'],
     parseHtml: 'htmlPath',
     validation: null
   }
   ```
4. Run validation script to verify
5. Update this README with new case description

### Modifying Existing Data
⚠️ **Warning:** Changing test data may break existing tests.

**Process:**
1. Document the reason for change
2. Update affected test specs
3. Re-run all material-review tests
4. Update metadata in `test-data-index.ts`
5. Commit changes with detailed message

## Integration with Test Specs

### Current Test Files Using This Data

1. **`document-preview.spec.ts`**
   - Uses: Both good and bad case images
   - Purpose: Test image rendering and navigation

2. **`ocr-results.spec.ts`**
   - Uses: HTML files with coordinates
   - Purpose: Test OCR data display and highlighting

3. **`validation-conclusion.spec.ts`**
   - Uses: Bad case for failure scenarios
   - Purpose: Test quality validation logic

4. **`material-sidebar.spec.ts`**
   - Uses: All files for navigation testing
   - Purpose: Test material navigation and status

5. **`page-integration.spec.ts`**
   - Uses: All files for end-to-end testing
   - Purpose: Test complete material review workflow

### Planned Test Files (Future)

- `upload-flow.spec.ts` - Material upload and replacement
- `coordinate-highlighting.spec.ts` - OCR coordinate visualization
- `material-completeness.spec.ts` - Completeness validation
- `audit-trail.spec.ts` - Operation history tracking

## Troubleshooting

### Issue: Files Not Found
**Symptoms:** Validation script shows ❌ for files

**Solution:**
1. Check if `docs/展示材料/` directory exists
2. Verify git clone completed successfully
3. Check for file name encoding issues (Chinese characters)
4. Run: `git status` to see if files are tracked

### Issue: HTML Files Cannot Be Parsed
**Symptoms:** Tests fail when reading HTML content

**Solution:**
1. Verify HTML file encoding is UTF-8
2. Check for corrupted HTML tags
3. Use browser to open HTML and inspect content
4. Re-export HTML from source if needed

### Issue: Images Cannot Be Loaded in Tests
**Symptoms:** Playwright cannot load test images

**Solution:**
1. Check file permissions (should be readable)
2. Verify absolute paths are correct for Windows
3. Use forward slashes `/` in test code, not backslashes
4. Check Playwright storage state has file access

## References

- **测试用例矩阵**: 根目录 `TEST_CASES.md`
- **验证报告**: 根目录 `VERIFICATION_REPORT.md`
- **材料审核测试环境**: 根目录 `MATERIAL_REVIEW_TEST_ENV_SETUP.md`

---

**Last Updated:** 2026-01-28
**Maintained By:** Development Team
**Status:** ✅ All test data verified and ready for use
