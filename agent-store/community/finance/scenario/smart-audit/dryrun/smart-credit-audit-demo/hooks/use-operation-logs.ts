/**
 * Hook for fetching operation logs
 */

import { useState, useEffect } from 'react'
import { getOperationLogs } from '@/lib/api/operation-logs'
import type { OperationLog } from '@/types/operation-log'

export function useOperationLogs(applicationId: string, enabled = true) {
  const [logs, setLogs] = useState<OperationLog[]>([])
  const [isLoading, setIsLoading] = useState(false)
  const [error, setError] = useState<Error | null>(null)

  useEffect(() => {
    if (!enabled || !applicationId) {
      return
    }

    let cancelled = false

    const fetchLogs = async () => {
      setIsLoading(true)
      setError(null)

      try {
        const data = await getOperationLogs(applicationId)
        if (!cancelled) {
          setLogs(data)
        }
      } catch (err) {
        if (!cancelled) {
          setError(err as Error)
        }
      } finally {
        if (!cancelled) {
          setIsLoading(false)
        }
      }
    }

    fetchLogs()

    return () => {
      cancelled = true
    }
  }, [applicationId, enabled])

  return { logs, isLoading, error }
}
