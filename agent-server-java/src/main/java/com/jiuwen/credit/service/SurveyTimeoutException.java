package com.jiuwen.credit.service;

/** 贷前调查工作流执行超时（映射 504）。 */
public class SurveyTimeoutException extends RuntimeException {

    public SurveyTimeoutException(String message) {
        super(message);
    }
}
