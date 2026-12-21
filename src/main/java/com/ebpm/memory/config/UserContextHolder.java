package com.ebpm.memory.config;

import com.ebpm.memory.model.UserContext;

/**
 * 当前请求用户上下文持有器（基于 ThreadLocal 实现）
 * <p>
 * 作用：在一次 HTTP 请求的整个执行链路中（Filter/Interceptor -> Controller -> Service -> Tool），
 * 绑定并传递当前认证通过的 {@link UserContext}，避免在每个业务方法参数里层层透传用户信息。
 * <p>
 * 安全性说明：
 * 1. 每个 HTTP 请求在 Tomcat 中由独立线程处理，ThreadLocal 可保证并发请求之间用户身份互不串扰；
 * 2. 必须在请求结束时（如拦截器 afterCompletion 或 Filter 的 finally 块中）调用 {@link #clear()}，
 *    防止线程池复用线程导致“上个用户的身份串到下个请求”或引发内存泄漏。
 */
public final class UserContextHolder { // final 修饰禁止被继承

    /**
     * 线程本地变量容器：为每个处理请求的线程保存一份独立的 UserContext 副本
     */
    private static final ThreadLocal<UserContext> HOLDER = new ThreadLocal<>();

    /**
     * 私有构造方法：禁止外部 new 实例化（标准静态工具类写法）
     */
    private UserContextHolder() {}

    /**
     * 将已鉴权的用户上下文绑定到当前线程
     * 通常在请求入口处（如认证过滤器 / 拦截器 preHandle）查询 sys_user 表验证通过后调用
     *
     * @param ctx 不可变的当前用户上下文对象
     */
    public static void set(UserContext ctx) {
        HOLDER.set(ctx);
    }

    /**
     * 获取当前线程绑定的用户上下文
     * 采用“快速失败（Fail-Fast）”策略：如果未设置上下文直接抛出异常，
     * 防止后续查库或操作记忆时在“无身份”状态下裸奔或越权。
     *
     * @return 当前线程对应的 UserContext（保证非 null）
     * @throws IllegalStateException 当当前线程未绑定用户上下文时抛出
     */
    public static UserContext get() {
        UserContext ctx = HOLDER.get();
        if (ctx == null) {
            throw new IllegalStateException("未检测到已认证的用户上下文");
        }
        return ctx;
    }

    /**
     * 清理当前线程中保存的用户上下文
     * 必须使用 remove() 而非 set(null)，彻底释放 ThreadLocalMap 中的 Entry：
     * 1. 防止 Tomcat 线程池复用线程时，下一个未登录或不同用户的请求读到残留身份（严重安全事故）；
     * 2. 防止 ThreadLocal 内存泄漏。
     */
    public static void clear() {
        HOLDER.remove();
    }
}