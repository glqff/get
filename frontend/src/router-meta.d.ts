import 'vue-router'

declare module 'vue-router' {
  interface RouteMeta {
    /** 顶栏标题 */
    title?: string
    /** 进入页面所需权限点 */
    perm?: string
    public?: boolean
    register?: boolean
    /** 页面自己管理滚动与留白（问数页） */
    full?: boolean
  }
}
