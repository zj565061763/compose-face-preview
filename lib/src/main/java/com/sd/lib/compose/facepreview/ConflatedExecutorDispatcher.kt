package com.sd.lib.compose.facepreview

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 将待执行值合并为构造时指定 [Executor] 上的一个任务，只处理执行时最新且仍有效的值 */
internal class ConflatedExecutorDispatcher<T : Any>(
  private val executor: Executor,
  private val onDispose: (T) -> Unit = {},
) {
  private val _pending = AtomicReference<PendingDispatch<T>?>()
  private val _isDispatchScheduled = AtomicBoolean(false)

  /** 提交最新值并释放被覆盖的旧值，值在入队前后已失效时直接释放 */
  fun submit(
    value: T,
    isCurrent: () -> Boolean,
    onValue: (T) -> Unit,
  ) {
    if (!isCurrent()) {
      onDispose(value)
      return
    }

    val pending = PendingDispatch(
      value = value,
      isCurrent = isCurrent,
      onValue = onValue,
    )
    _pending.getAndSet(pending)?.also(::dispose)
    if (!isCurrent()) {
      if (_pending.compareAndSet(pending, null)) dispose(pending)
      return
    }

    schedule()
  }

  /** 清空并释放当前尚未执行的待处理值 */
  fun clear() {
    _pending.getAndSet(null)?.also(::dispose)
  }

  /** 确保同一时刻最多只向 [executor] 投递一个待执行的分发任务 */
  private fun schedule() {
    if (!_isDispatchScheduled.compareAndSet(false, true)) return
    try {
      executor.execute(::dispatch)
    } catch (error: Throwable) {
      _isDispatchScheduled.set(false)
      clear()
      throw error
    }
  }

  /** 取出当前最新有效值执行回调并在结束后释放，执行期间若有新值到达则继续调度 */
  private fun dispatch() {
    val pending = _pending.getAndSet(null)
    try {
      if (pending != null && pending.isCurrent()) pending.onValue(pending.value)
    } finally {
      pending?.also(::dispose)
      _isDispatchScheduled.set(false)
      if (_pending.get() != null) schedule()
    }
  }

  private fun dispose(pending: PendingDispatch<T>) {
    onDispose(pending.value)
  }
}

private class PendingDispatch<T : Any>(
  val value: T,
  val isCurrent: () -> Boolean,
  val onValue: (T) -> Unit,
)
