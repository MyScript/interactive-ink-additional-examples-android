// Copyright @ MyScript. All rights reserved.

package com.myscript.iink.refinement.ink.serialization

data class InkRoot(
    val version: String,
    val type: String,
    val id: String,
    val items: List<InkFormat>
)
