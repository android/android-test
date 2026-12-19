/*
 * Copyright (C) 2026 The Android Open Source Project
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
package androidx.test.services.events.internal;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ThrowablesTest {

  private static final StackTraceElement[] TEST_STACK = {
    new StackTraceElement("example.SomeTest", "test", "SomeTest.java", 1),
    new StackTraceElement(
        "sun.reflect.NativeMethodAccessorImpl", "invoke0", "NativeMethodAccessorImpl.java", -2),
    new StackTraceElement("java.lang.reflect.Method", "invoke", "Method.java", 1),
    new StackTraceElement(
        "org.junit.runners.model.FrameworkMethod$1",
        "runReflectiveCall",
        "FrameworkMethod.java",
        1),
    new StackTraceElement("org.junit.runners.ParentRunner", "run", "ParentRunner.java", 1),
  };

  @Test
  public void getTrimmedStackTraceIncludesCauseWhenToStringChanges() {
    Throwable cause = new IllegalStateException("root cause");
    Throwable exception = new ChangingToStringException(cause);

    String trace = Throwables.getTrimmedStackTrace(exception);

    assertTrue(trace, trace.contains("Caused by: java.lang.IllegalStateException: root cause"));
  }

  private static final class ChangingToStringException extends Exception {
    private int calls;

    ChangingToStringException(Throwable cause) {
      super("outer", cause);
      setStackTrace(TEST_STACK);
    }

    @Override
    public String toString() {
      String value = super.toString();
      if (calls++ < 2) {
        return value;
      }
      StringBuilder extended = new StringBuilder(value);
      for (int i = 0; i < 5000; i++) {
        extended.append('x');
      }
      return extended.toString();
    }
  }
}
