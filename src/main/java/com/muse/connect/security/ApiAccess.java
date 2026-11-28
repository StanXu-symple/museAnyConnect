package com.muse.connect.security;

import com.muse.connect.constant.RouteConstants;
import com.muse.connect.model.ApiKeyScope;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明式 API 访问权限注解，可标注在 Controller 类或方法上（方法级注解优先于类级注解）。
 * <p>
 * 默认安全策略为“未标注即仅限管理员会话（adminOnly）”：
 * <ul>
 *     <li>标注在数据面中转/只读接口上时，指定允许访问的 {@link ApiKeyScope} 以及可选的连接器路径变量名；</li>
 *     <li>未标注该注解或显式标注 {@code adminOnly = true} 的 {@code /api/**} 接口，一律禁止 API Key 访问（返回 403）。</li>
 * </ul>
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface ApiAccess {

    /** 是否强制仅限管理员会话 + CSRF 访问（优先级高于 scope） */
    boolean adminOnly() default false;

    /** 允许 API Key 访问时所需的最小权限 Scope */
    ApiKeyScope scope() default ApiKeyScope.CONNECTORS_READ;

    /** 用于校验 API Key 连接器白名单（allowedProfileIds）的路径变量名称，留空表示不绑定具体连接器 */
    String profileIdParam() default RouteConstants.EMPTY;
}
