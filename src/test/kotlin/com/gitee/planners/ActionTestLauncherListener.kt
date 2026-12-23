package com.gitee.planners

import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtensionContext

/**
 * JUnit Jupiter 自动扩展：在任意单测运行前确保前置插件 `Action` 的底层服务已安装。
 */
class ActionTestLauncherListener : BeforeAllCallback, BeforeEachCallback {

    override fun beforeAll(context: ExtensionContext) {
        ActionTestBootstrap.ensureInstalled()
    }

    override fun beforeEach(context: ExtensionContext) {
        ActionTestBootstrap.ensureInstalled()
    }
}
