/*
 * Copyright (C) 2026 The Isoline Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.isoline.carmode

import java.lang.ref.WeakReference

/**
 * The map slot's task as the car screen knows it, for the rest of the app: the recents
 * carousel leaves exactly that task out. -1: none, or not known in this process.
 *
 * Owned by one CarHomeActivity instance at a time: each new instance [claim]s it in
 * onCreate (resetting it to -1); only the current owner can [update] or [clear] it, so an
 * older instance still finishing (its callbacks, its onDestroy) cannot change what a newer
 * one published. The car screen keeps its own copy and never reads this.
 */
object CarSlot {
    private var owner: WeakReference<Any>? = null
    @Volatile var taskId = -1
        private set

    @Synchronized
    fun claim(owner: Any) {
        this.owner = WeakReference(owner)
        taskId = -1
    }

    @Synchronized
    fun update(owner: Any, taskId: Int) {
        if (this.owner?.get() !== owner) return
        this.taskId = taskId
    }

    @Synchronized
    fun clear(owner: Any) {
        if (this.owner?.get() !== owner) return
        this.owner = null
        taskId = -1
    }
}
