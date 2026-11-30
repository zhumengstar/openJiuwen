import { test, expect } from '@playwright/test'

test.describe('Homepage - Visual Regression', () => {
  test('should match navigation header snapshot', async ({ page }) => {
    await page.goto('/')
    const header = page.locator('header').first()
    await expect(header).toHaveScreenshot('navigation-header.png')
  })

  test('should match title section snapshot', async ({ page }) => {
    await page.goto('/')
    const titleSection = page.locator('section').first()
    await expect(titleSection).toHaveScreenshot('title-section.png')
  })

  test('should match flow highlights snapshot', async ({ page }) => {
    await page.goto('/')
    const flowSection = page.locator('section').nth(1)
    await expect(flowSection).toHaveScreenshot('flow-highlights.png')
  })

  test('should match system cards snapshot - all', async ({ page }) => {
    await page.goto('/')
    const cardsSection = page.locator('section').nth(2)
    await expect(cardsSection).toHaveScreenshot('system-cards-all.png')
  })

  test('should match system cards snapshot - frontend', async ({ page }) => {
    await page.goto('/')
    await page.getByRole('button', { name: '前台系统' }).click()
    await page.waitForTimeout(300) // Wait for transition
    const cardsSection = page.locator('section').nth(2)
    await expect(cardsSection).toHaveScreenshot('system-cards-frontend.png')
  })
})
