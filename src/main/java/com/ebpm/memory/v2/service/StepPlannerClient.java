package com.ebpm.memory.v2.service;

import com.ebpm.memory.v2.model.V2Dtos.StepRequestDto;
import com.ebpm.memory.v2.model.V2Dtos.StepResponseDto;

/**
 * Python 单步规划客户端抽象（Java 主动调用，支持隔离替身测试）。
 */
public interface StepPlannerClient {

    class StepCallException extends RuntimeException {
        private final String code;
        private final boolean retryable;

        public StepCallException(String code, String message, boolean retryable, Throwable cause) {
            super(message, cause);
            this.code = code;
            this.retryable = retryable;
        }

        public String getCode() {
            return code;
        }

        public boolean isRetryable() {
            return retryable;
        }
    }

    StepResponseDto decideStep(StepRequestDto request);
}
