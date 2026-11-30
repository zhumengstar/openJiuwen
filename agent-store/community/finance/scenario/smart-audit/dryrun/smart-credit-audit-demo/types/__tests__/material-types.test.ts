import { describe, it, expect } from 'vitest'
import {
  MaterialCategory,
  MaterialType,
  MaterialStatus,
  Material,
  PERSONAL_CREDIT_MATERIALS,
} from '../material'

describe('Material Types (RED - Initial Import Test)', () => {
  it('should export MaterialCategory type', () => {
    // TypeScript compile-time check
    const category: MaterialCategory = '基础身份类'
    expect(category).toBeDefined()
  })

  it('should have exactly 11 material types with correct codes', () => {
    const expectedTypes: MaterialType[] = [
      'id_card',
      'face_verification',
      'household_register',
      'bank_statement',
      'income_certificate',
      'tax_certificate',
      'social_security',
      'property_certificate',
      'loan_clearance',
      'loan_application',
      'authorization_agreement',
    ]
    expect(expectedTypes.length).toBe(11)
  })

  it('should have 4 categories', () => {
    const categories: MaterialCategory[] = [
      '基础身份类',
      '还款能力类',
      '信用历史类',
      '业务申请类',
    ]
    expect(categories.length).toBe(4)
  })

  it('should have valid status types', () => {
    const statuses: MaterialStatus[] = ['uploaded', 'completed', 'optional', 'conditional']
    expect(statuses.length).toBe(4)
  })

  it('PERSONAL_CREDIT_MATERIALS should contain 11 materials with proper structure', () => {
    expect(PERSONAL_CREDIT_MATERIALS).toHaveLength(11)

    // Verify structure
    PERSONAL_CREDIT_MATERIALS.forEach((material) => {
      expect(material).toHaveProperty('type')
      expect(material).toHaveProperty('name')
      expect(material).toHaveProperty('category')
      expect(material).toHaveProperty('sortOrder')
      expect(typeof material.type).toBe('string')
      expect(typeof material.name).toBe('string')
      expect(typeof material.category).toBe('string')
      expect(typeof material.sortOrder).toBe('number')
    })
  })

  it('should have correct categorization (4类11种)', () => {
    const categories = new Map<MaterialCategory, number>()

    PERSONAL_CREDIT_MATERIALS.forEach((material) => {
      const count = categories.get(material.category) ?? 0
      categories.set(material.category, count + 1)
    })

    // 基础身份类: 3种
    expect(categories.get('基础身份类')).toBe(3)
    // 还款能力类: 5种
    expect(categories.get('还款能力类')).toBe(5)
    // 信用历史类: 1种
    expect(categories.get('信用历史类')).toBe(1)
    // 业务申请类: 2种
    expect(categories.get('业务申请类')).toBe(2)
  })

  it('should have all required material types in PERSONAL_CREDIT_MATERIALS', () => {
    const types = PERSONAL_CREDIT_MATERIALS.map((m) => m.type)

    // 基础身份类 (3)
    expect(types).toContain('id_card')
    expect(types).toContain('face_verification')
    expect(types).toContain('household_register')

    // 还款能力类 (5)
    expect(types).toContain('bank_statement')
    expect(types).toContain('income_certificate')
    expect(types).toContain('tax_certificate')
    expect(types).toContain('social_security')
    expect(types).toContain('property_certificate')

    // 信用历史类 (1)
    expect(types).toContain('loan_clearance')

    // 业务申请类 (2)
    expect(types).toContain('loan_application')
    expect(types).toContain('authorization_agreement')
  })
})
