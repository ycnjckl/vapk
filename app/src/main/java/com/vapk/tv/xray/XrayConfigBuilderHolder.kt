package com.vapk.tv.xray

import com.vapk.core.config.XrayConfigBuilder

/** Shared stateless builder instance to avoid repeatedly constructing it in hot paths. */
object XrayConfigBuilderHolder {
    val builder = XrayConfigBuilder()
}
