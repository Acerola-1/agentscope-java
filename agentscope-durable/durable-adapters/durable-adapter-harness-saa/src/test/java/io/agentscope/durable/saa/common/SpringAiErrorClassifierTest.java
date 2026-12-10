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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.agentscope.durable.DurableException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

class SpringAiErrorClassifierTest {

    @SuppressWarnings("unused")
    static final class HttpStatusException extends RuntimeException {
        private final int statusCode;

        HttpStatusException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }

        public int getRawStatusCode() {
            return statusCode;
        }
    }

    @Test
    void classifiesTransientAndNonTransientFailures() {
        assertEquals(
                DurableException.Code.UNAVAILABLE,
                SpringAiErrorClassifier.classify(new HttpStatusException(429, "rate limited"))
                        .code());
        assertEquals(
                DurableException.Code.UNAVAILABLE,
                SpringAiErrorClassifier.classify(new HttpStatusException(503, "unavailable"))
                        .code());
        assertEquals(
                DurableException.Code.UNAVAILABLE,
                SpringAiErrorClassifier.classify(new HttpStatusException(408, "timeout")).code());
        assertEquals(
                DurableException.Code.UNAVAILABLE,
                SpringAiErrorClassifier.classify(
                                new RuntimeException(new SocketTimeoutException("read timed out")))
                        .code());
        assertEquals(
                DurableException.Code.UNAVAILABLE,
                SpringAiErrorClassifier.classify(new IOException("connection reset")).code());
        assertEquals(
                DurableException.Code.UNAVAILABLE,
                SpringAiErrorClassifier.classify(new TimeoutException("deadline")).code());

        for (int status : new int[] {400, 401, 403, 404}) {
            assertEquals(
                    DurableException.Code.INVALID,
                    SpringAiErrorClassifier.classify(new HttpStatusException(status, "client"))
                            .code());
        }
        assertEquals(
                DurableException.Code.INVALID,
                SpringAiErrorClassifier.classify(new IllegalArgumentException("bad option"))
                        .code());

        var existing = new DurableException(DurableException.Code.FENCED, "stale lease");
        assertSame(existing, SpringAiErrorClassifier.classify(new RuntimeException(existing)));

        assertEquals(
                DurableException.Code.UNAVAILABLE,
                SpringAiErrorClassifier.classify(new SdkStatusCodeException(429, "rate limit"))
                        .code());
        assertEquals(
                DurableException.Code.INVALID,
                SpringAiErrorClassifier.classify(new SdkStatusCodeException(404, "missing model"))
                        .code());
        assertEquals(
                DurableException.Code.UNAVAILABLE,
                SpringAiErrorClassifier.classify(
                                new WrappedStatusObjectException(
                                        new PackagePrivateStatusCode(503), "down"))
                        .code());
    }

    public interface PublicStatusCode {
        int value();
    }

    private static final class PackagePrivateStatusCode implements PublicStatusCode {
        private final int value;

        private PackagePrivateStatusCode(int value) {
            this.value = value;
        }

        @Override
        public int value() {
            return value;
        }
    }

    @SuppressWarnings("unused")
    static final class SdkStatusCodeException extends RuntimeException {
        private final int code;

        SdkStatusCodeException(int code, String message) {
            super(message);
            this.code = code;
        }

        public int statusCode() {
            return code;
        }
    }

    @SuppressWarnings("unused")
    static final class WrappedStatusObjectException extends RuntimeException {
        private final PublicStatusCode code;

        WrappedStatusObjectException(PublicStatusCode code, String message) {
            super(message);
            this.code = code;
        }

        public PublicStatusCode getStatusCode() {
            return code;
        }
    }
}
