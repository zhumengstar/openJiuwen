/**
 * IAM Token Proxy API Route
 *
 * Proxies requests to Example Cloud IAM token endpoint to avoid CORS issues.
 * Server-side requests are not subject to browser CORS restrictions.
 */

import { NextRequest, NextResponse } from 'next/server'

// Example Cloud IAM Configuration
// 凭据从环境变量注入（见 .env.local，已 gitignore 不会提交），禁止硬编码口令
const IAM_CONFIG = {
  url: 'https://iam.example-cloud.com/v3/auth/tokens',
  domain: process.env.HW_IAM_DOMAIN ?? '',
  username: process.env.HW_IAM_USERNAME ?? '',
  password: process.env.HW_IAM_PASSWORD ?? '',
  projectName: process.env.HW_IAM_PROJECT_NAME ?? 'cn-north-4',
}

export async function POST(request: NextRequest) {
  try {
    // 未配置凭据时直接返回，避免把空口令发往 IAM
    if (!IAM_CONFIG.password || !IAM_CONFIG.username || !IAM_CONFIG.domain) {
      return NextResponse.json(
        { error: 'IAM credentials not configured (HW_IAM_DOMAIN/USERNAME/PASSWORD env vars missing)' },
        { status: 500 }
      )
    }
    // Construct IAM token request body
    const tokenRequestBody = {
      auth: {
        identity: {
          methods: ['password'],
          password: {
            user: {
              domain: { name: IAM_CONFIG.domain },
              name: IAM_CONFIG.username,
              password: IAM_CONFIG.password,
            },
          },
        },
        scope: {
          project: {
            name: IAM_CONFIG.projectName,
          },
        },
      },
    }

    // Make request to Example Cloud IAM
    const response = await fetch(IAM_CONFIG.url, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
      },
      body: JSON.stringify(tokenRequestBody),
    })

    if (!response.ok) {
      const errorText = await response.text()
      console.error('IAM token request failed:', response.status, errorText)
      return NextResponse.json(
        { error: 'Failed to acquire IAM token', status: response.status },
        { status: response.status }
      )
    }

    // Extract token from response headers
    const token = response.headers.get('X-Subject-Token')
    if (!token) {
      return NextResponse.json(
        { error: 'X-Subject-Token header not found in response' },
        { status: 500 }
      )
    }

    // Return token to client
    return NextResponse.json(
      { token },
      {
        status: 200,
        headers: {
          // Cache token for 24 hours
          'Cache-Control': 'public, max-age=86400',
        },
      }
    )
  } catch (error) {
    console.error('Error in token proxy:', error)
    return NextResponse.json(
      { error: 'Internal server error', message: error instanceof Error ? error.message : 'Unknown error' },
      { status: 500 }
    )
  }
}

// OPTIONS handler for CORS preflight
export async function OPTIONS() {
  return new NextResponse(null, {
    status: 200,
    headers: {
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Allow-Methods': 'POST, OPTIONS',
      'Access-Control-Allow-Headers': 'Content-Type',
    },
  })
}
