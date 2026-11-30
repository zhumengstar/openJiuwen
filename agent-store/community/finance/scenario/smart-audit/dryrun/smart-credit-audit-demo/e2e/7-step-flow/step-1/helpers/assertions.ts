/**
 * Custom assertion functions for E2E tests
 */

import { expect, type Locator } from '@playwright/test';

/**
 * Verify CSS property value
 * @param locator - Element locator
 * @param property - CSS property name
 * @param value - Expected CSS value
 */
export async function expectCSS(
  locator: Locator,
  property: string,
  value: string
): Promise<void> {
  const actualValue = await locator.evaluate(
    (el, prop) => window.getComputedStyle(el).getPropertyValue(prop),
    property
  );
  expect(actualValue.trim()).toBe(value);
}

/**
 * Verify element dimensions
 * @param locator - Element locator
 * @param width - Expected width (optional)
 * @param height - Expected height (optional)
 */
export async function expectDimensions(
  locator: Locator,
  width?: number,
  height?: number
): Promise<void> {
  const box = await locator.boundingBox();
  expect(box).not.toBeNull();

  if (width !== undefined) {
    expect(box!.width).toBe(width);
  }

  if (height !== undefined) {
    expect(box!.height).toBe(height);
  }
}

/**
 * Verify Chinese currency format with thousand separators and 2 decimals
 * Example: ¥50,000.00
 * @param locator - Element locator
 * @param amount - Expected amount (e.g., 50000)
 */
export async function expectAmountFormat(
  locator: Locator,
  amount: number
): Promise<void> {
  const text = await locator.textContent();
  expect(text).not.toBeNull();

  // Format expected: ¥X,XXX.XX with thousand separators and 2 decimals
  const formatted = `¥${amount.toLocaleString('zh-CN', {
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  })}`;

  expect(text!.trim()).toBe(formatted);
}

/**
 * Verify time format MM-DD HH:mm
 * Example: 01-26 14:30
 * @param locator - Element locator
 * @param dateString - ISO date string or Date object
 */
export async function expectTimeFormat(
  locator: Locator,
  dateString: string | Date
): Promise<void> {
  const text = await locator.textContent();
  expect(text).not.toBeNull();

  const date = typeof dateString === 'string' ? new Date(dateString) : dateString;
  const month = String(date.getMonth() + 1).padStart(2, '0');
  const day = String(date.getDate()).padStart(2, '0');
  const hours = String(date.getHours()).padStart(2, '0');
  const minutes = String(date.getMinutes()).padStart(2, '0');

  const formatted = `${month}-${day} ${hours}:${minutes}`;
  expect(text!.trim()).toBe(formatted);
}
