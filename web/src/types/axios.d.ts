import 'axios'

declare module 'axios' {
  export interface AxiosRequestConfig {
    /** 轮询/后台请求静默失败，不弹全局错误提示 */
    silent?: boolean
  }
}