/**
 * 本地JSON数据库 - 模拟Supabase客户端API
 * 用于演示和测试，无需网络连接
 */

import dbData from './data/db.json'

type TableName = keyof typeof dbData
type FilterOperator = 'eq' | 'neq' | 'gt' | 'gte' | 'lt' | 'lte' | 'in' | 'is' | 'like' | 'ilike'

interface Filter {
  column: string
  operator: FilterOperator
  value: any
}

class QueryBuilder<T = any> {
  private tableName: TableName
  private filters: Filter[] = []
  private selectColumns: string = '*'
  private orderByColumn?: string
  private orderAscending: boolean = true
  private limitCount?: number
  private offsetCount: number = 0
  private isSingleResult: boolean = false

  constructor(tableName: TableName) {
    this.tableName = tableName
  }

  select(columns: string = '*'): this {
    this.selectColumns = columns
    return this
  }

  eq(column: string, value: any): this {
    this.filters.push({ column, operator: 'eq', value })
    return this
  }

  neq(column: string, value: any): this {
    this.filters.push({ column, operator: 'neq', value })
    return this
  }

  gt(column: string, value: any): this {
    this.filters.push({ column, operator: 'gt', value })
    return this
  }

  gte(column: string, value: any): this {
    this.filters.push({ column, operator: 'gte', value })
    return this
  }

  lt(column: string, value: any): this {
    this.filters.push({ column, operator: 'lt', value })
    return this
  }

  lte(column: string, value: any): this {
    this.filters.push({ column, operator: 'lte', value })
    return this
  }

  in(column: string, values: any[]): this {
    this.filters.push({ column, operator: 'in', value: values })
    return this
  }

  is(column: string, value: any): this {
    this.filters.push({ column, operator: 'is', value })
    return this
  }

  like(column: string, pattern: string): this {
    this.filters.push({ column, operator: 'like', value: pattern })
    return this
  }

  ilike(column: string, pattern: string): this {
    this.filters.push({ column, operator: 'ilike', value: pattern })
    return this
  }

  order(column: string, options?: { ascending?: boolean }): this {
    this.orderByColumn = column
    this.orderAscending = options?.ascending ?? true
    return this
  }

  limit(count: number): this {
    this.limitCount = count
    return this
  }

  range(from: number, to: number): this {
    this.offsetCount = from
    this.limitCount = to - from + 1
    return this
  }

  single(): this {
    this.isSingleResult = true
    this.limitCount = 1
    return this
  }

  maybeSingle(): this {
    this.isSingleResult = true
    this.limitCount = 1
    return this
  }

  private applyFilters(data: any[]): any[] {
    return data.filter((row) => {
      return this.filters.every((filter) => {
        const value = this.getNestedValue(row, filter.column)

        switch (filter.operator) {
          case 'eq':
            return value === filter.value
          case 'neq':
            return value !== filter.value
          case 'gt':
            return value > filter.value
          case 'gte':
            return value >= filter.value
          case 'lt':
            return value < filter.value
          case 'lte':
            return value <= filter.value
          case 'in':
            return filter.value.includes(value)
          case 'is':
            if (filter.value === null) return value === null
            return value === filter.value
          case 'like':
            return new RegExp(filter.value.replace(/%/g, '.*')).test(String(value))
          case 'ilike':
            return new RegExp(filter.value.replace(/%/g, '.*'), 'i').test(String(value))
          default:
            return true
        }
      })
    })
  }

  private getNestedValue(obj: any, path: string): any {
    return path.split('.').reduce((current, key) => current?.[key], obj)
  }

  private applyOrder(data: any[]): any[] {
    if (!this.orderByColumn) return data

    return [...data].sort((a, b) => {
      const aVal = this.getNestedValue(a, this.orderByColumn!)
      const bVal = this.getNestedValue(b, this.orderByColumn!)

      if (aVal === bVal) return 0

      const comparison = aVal > bVal ? 1 : -1
      return this.orderAscending ? comparison : -comparison
    })
  }

  private applyPagination(data: any[]): any[] {
    let result = data.slice(this.offsetCount)

    if (this.limitCount !== undefined) {
      result = result.slice(0, this.limitCount)
    }

    return result
  }

  private selectFields(data: any[]): any[] {
    if (this.selectColumns === '*') return data

    const fields = this.selectColumns.split(',').map(f => f.trim())

    return data.map(row => {
      const selected: any = {}
      fields.forEach(field => {
        if (field.includes('(') && field.includes(')')) {
          // 支持聚合函数，简化处理
          selected[field] = this.getNestedValue(row, field)
        } else {
          selected[field] = this.getNestedValue(row, field)
        }
      })
      return selected
    })
  }

  async then(
    onfulfilled?: (value: { data: T | T[] | null; error: null }) => any,
    onrejected?: (reason: any) => any
  ): Promise<{ data: T | T[] | null; error: null }> {
    try {
      // 获取表数据的副本（避免修改原始数据）
      let data = JSON.parse(JSON.stringify(dbData[this.tableName])) as any[]

      // 应用过滤器
      data = this.applyFilters(data)

      // 应用排序
      data = this.applyOrder(data)

      // 应用分页
      data = this.applyPagination(data)

      // 应用字段选择
      data = this.selectFields(data)

      // 返回结果
      const result = this.isSingleResult
        ? (data.length > 0 ? data[0] : null)
        : data

      const response = { data: result as T | T[] | null, error: null }

      if (onfulfilled) {
        return onfulfilled(response)
      }

      return response
    } catch (error) {
      const errorResponse = { data: null, error }

      if (onrejected) {
        return onrejected(errorResponse)
      }

      return errorResponse as any
    }
  }
}

class LocalSupabaseClient {
  from<T = any>(table: TableName): QueryBuilder<T> {
    return new QueryBuilder<T>(table)
  }

  // Storage API 模拟
  storage = {
    from: (bucket: string) => ({
      upload: async (path: string, file: File) => {
        // 模拟文件上传
        return {
          data: { path: `/storage/${bucket}/${path}` },
          error: null
        }
      },
      getPublicUrl: (path: string) => {
        return {
          data: { publicUrl: `/storage/${bucket}/${path}` }
        }
      },
      list: async (path?: string) => {
        return {
          data: [],
          error: null
        }
      },
      remove: async (paths: string[]) => {
        return {
          data: {},
          error: null
        }
      }
    })
  }

  // Auth API 模拟
  auth = {
    getSession: async () => {
      return {
        data: {
          session: {
            user: {
              id: 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
              email: 'user01@example.com'
            }
          }
        },
        error: null
      }
    },
    signInWithPassword: async (credentials: { email: string; password: string }) => {
      return {
        data: {
          user: {
            id: 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
            email: credentials.email
          },
          session: {}
        },
        error: null
      }
    },
    signOut: async () => {
      return { error: null }
    }
  }
}

// 创建单例实例
export const localDB = new LocalSupabaseClient()

// 类型导出
export type { QueryBuilder }
