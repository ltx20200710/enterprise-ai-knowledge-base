import axios, {
  AxiosError,
  type AxiosInstance,
  type AxiosResponse,
  type InternalAxiosRequestConfig,
} from 'axios'
import type { ApiResponse } from '@/types/api'
import { newRequestId } from '@/utils/format'

/**
 * Axios 统一封装：
 * - 请求拦截器注入 JWT 与链路 ID（X-Request-Id）；
 * - 响应拦截器解包统一响应 { code, message, data }，code!==0 抛 ApiError；
 * - 401（登录/注册/公开部门接口除外）触发未授权回调：清登录态并跳登录页。
 */

export class ApiError extends Error {
  readonly status: number
  readonly code: number
  readonly requestId: string

  constructor(message: string, status: number, code: number, requestId: string) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
    this.requestId = requestId
  }
}

type TokenProvider = () => string
type UnauthorizedHandler = () => void

let tokenProvider: TokenProvider = () => ''
let unauthorizedHandler: UnauthorizedHandler | null = null

export function setTokenProvider(provider: TokenProvider): void {
  tokenProvider = provider
}

export function setUnauthorizedHandler(handler: UnauthorizedHandler): void {
  unauthorizedHandler = handler
}

export function currentToken(): string {
  return tokenProvider()
}

export function notifyUnauthorized(): void {
  unauthorizedHandler?.()
}

const PUBLIC_PATHS = ['/auth/login', '/auth/register', '/departments']

function isPublicPath(url: string | undefined): boolean {
  return !!url && PUBLIC_PATHS.some((p) => url === p || url.startsWith(`${p}?`))
}

interface ErrorBody {
  code?: number
  message?: string
}

function toApiError(error: AxiosError<ErrorBody>, fallbackRequestId: string): ApiError {
  const status = error.response?.status ?? 0
  const body = error.response?.data
  const headerId = error.response?.headers?.['x-request-id']
  const requestId = typeof headerId === 'string' && headerId ? headerId : fallbackRequestId
  if (!error.response) {
    const message = error.code === 'ECONNABORTED' ? '请求超时，请稍后重试' : '网络异常，请检查网络后重试'
    return new ApiError(message, 0, 0, requestId)
  }
  return new ApiError(body?.message || `请求失败（HTTP ${status}）`, status, body?.code ?? status, requestId)
}

export const API_BASE = import.meta.env.VITE_API_BASE_URL || '/api'

export const http: AxiosInstance = axios.create({
  baseURL: API_BASE,
  timeout: 30000,
  headers: { 'Content-Type': 'application/json' },
})

http.interceptors.request.use((config: InternalAxiosRequestConfig) => {
  config.headers.set('X-Request-Id', newRequestId())
  const token = tokenProvider()
  if (token) config.headers.set('Authorization', `Bearer ${token}`)
  return config
})

http.interceptors.response.use(
  (response) => {
    const body = response.data as ApiResponse<unknown> | null
    if (body && typeof body === 'object' && 'code' in body) {
      if (body.code !== 0) {
        const headerId = response.headers['x-request-id']
        const sentId = response.config.headers.get('X-Request-Id')
        throw new ApiError(
          body.message || '请求失败，请重试',
          response.status,
          body.code,
          typeof headerId === 'string' && headerId ? headerId : typeof sentId === 'string' ? sentId : '',
        )
      }
      return body.data as AxiosResponse
    }
    return body as unknown as AxiosResponse
  },
  (error: AxiosError<ErrorBody>) => {
    const sentId = error.config?.headers?.get('X-Request-Id')
    const apiError = toApiError(error, typeof sentId === 'string' ? sentId : '')
    if (apiError.status === 401 && !isPublicPath(error.config?.url)) {
      unauthorizedHandler?.()
    }
    return Promise.reject(apiError)
  },
)

/** 类型化请求助手：T 为 data 的类型，拦截器已完成解包。 */
export function get<T>(url: string, params?: Record<string, unknown>): Promise<T> {
  return http.get(url, { params }) as Promise<T>
}

export function post<T, D = unknown>(url: string, data?: D): Promise<T> {
  return http.post(url, data ?? {}) as Promise<T>
}

export function put<T, D = unknown>(url: string, data?: D): Promise<T> {
  return http.put(url, data ?? {}) as Promise<T>
}

export function del<T>(url: string): Promise<T> {
  return http.delete(url) as Promise<T>
}

export function errorMessage(err: unknown, fallback = '操作失败，请稍后重试'): string {
  if (err instanceof ApiError) return err.message
  if (err instanceof Error && err.message) return err.message
  return fallback
}
