/*
 * Copyright 2024-2026 the original author or authors.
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
package io.agentscope.durable.saa.common;

import io.agentscope.durable.DurableException;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/**
 * Classifies Spring AI model and transport failures into Durable retryable ({@link
 * DurableException.Code#UNAVAILABLE}) or deterministic non-retryable ({@link
 * DurableException.Code#INVALID}) errors without taking hard dependencies on optional Web/Retry
 * starters.
 */
public final class SpringAiErrorClassifier {
    private SpringAiErrorClassifier() {}

    public static DurableException classify(Throwable failure) {
        if (failure == null) {
            return new DurableException(
                    DurableException.Code.INVALID, "Spring AI execution failed");
        }
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = failure;
                current != null && seen.add(current);
                current = current.getCause()) {
            if (current instanceof DurableException durable) {
                return durable;
            }
        }
        seen.clear();
        for (Throwable current = failure;
                current != null && seen.add(current);
                current = current.getCause()) {
            Integer status = extractHttpStatus(current);
            if (status != null) {
                DurableException.Code code =
                        isRetryableStatus(status)
                                ? DurableException.Code.UNAVAILABLE
                                : DurableException.Code.INVALID;
                return wrap(code, failure);
            }
            if (hasClassName(current, "org.springframework.ai.retry.TransientAiException")
                    || hasClassName(
                            current, "org.springframework.web.client.ResourceAccessException")
                    || hasClassName(
                            current,
                            "org.springframework.web.reactive.function.client.WebClientRequestException")) {
                return wrap(DurableException.Code.UNAVAILABLE, failure);
            }
            if (hasClassName(current, "org.springframework.ai.retry.NonTransientAiException")) {
                return wrap(DurableException.Code.INVALID, failure);
            }
            if (current instanceof IOException || current instanceof TimeoutException) {
                return wrap(DurableException.Code.UNAVAILABLE, failure);
            }
        }
        return wrap(DurableException.Code.INVALID, failure);
    }

    private static boolean isRetryableStatus(int status) {
        return status == 408 || status == 429 || (status >= 500 && status < 600);
    }

    private static DurableException wrap(DurableException.Code code, Throwable failure) {
        String message =
                failure.getMessage() == null || failure.getMessage().isBlank()
                        ? "Spring AI invocation failed"
                        : failure.getMessage();
        return new DurableException(code, message, failure);
    }

    private static boolean hasClassName(Throwable error, String targetName) {
        for (Class<?> type = error.getClass(); type != null; type = type.getSuperclass()) {
            if (targetName.equals(type.getName())) {
                return true;
            }
        }
        return false;
    }

    private static Integer extractHttpStatus(Throwable error) {
        for (String methodName : new String[] {"getStatusCode", "getRawStatusCode", "statusCode"}) {
            try {
                Method method = findPublicMethod(error.getClass(), methodName);
                if (method == null) {
                    continue;
                }
                Object result = method.invoke(error);
                if (result instanceof Number number) {
                    return number.intValue();
                }
                if (result != null) {
                    Method valueMethod = findPublicMethod(result.getClass(), "value");
                    if (valueMethod == null) {
                        continue;
                    }
                    Object value = valueMethod.invoke(result);
                    if (value instanceof Number number) {
                        return number.intValue();
                    }
                }
            } catch (ReflectiveOperationException ignored) {
                // Not exposed by this exception type.
            }
        }
        return null;
    }

    private static Method findPublicMethod(Class<?> type, String name) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            if (Modifier.isPublic(current.getModifiers())) {
                Method direct = publicZeroArgMethod(current, name);
                if (direct != null) {
                    return direct;
                }
            }
            for (Class<?> iface : current.getInterfaces()) {
                Method fromInterface = findPublicInterfaceMethod(iface, name);
                if (fromInterface != null) {
                    return fromInterface;
                }
            }
        }
        Method fallback = publicZeroArgMethod(type, name);
        if (fallback != null) {
            fallback.trySetAccessible();
        }
        return fallback;
    }

    private static Method findPublicInterfaceMethod(Class<?> iface, String name) {
        if (Modifier.isPublic(iface.getModifiers())) {
            Method method = publicZeroArgMethod(iface, name);
            if (method != null) {
                return method;
            }
        }
        for (Class<?> parent : iface.getInterfaces()) {
            Method found = findPublicInterfaceMethod(parent, name);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static Method publicZeroArgMethod(Class<?> type, String name) {
        try {
            Method method = type.getMethod(name);
            if (Modifier.isPublic(method.getModifiers()) && method.getParameterCount() == 0) {
                return method;
            }
        } catch (NoSuchMethodException ignored) {
            // Not declared on this type.
        }
        return null;
    }
}
