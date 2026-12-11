// SPDX-License-Identifier: Apache-2.0
package app.cash.zipline;

/**
 * 执行中断回调：引擎在执行脚本期间频繁轮询，返回 true 即中止执行。
 */
public interface InterruptHandler {
  boolean poll();
}
