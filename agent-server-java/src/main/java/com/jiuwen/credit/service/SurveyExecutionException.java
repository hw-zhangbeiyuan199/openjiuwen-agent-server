package com.jiuwen.credit.service;

/** 贷前调查执行异常（工作流内部错误，映射 500）。 */
public class SurveyExecutionException extends RuntimeException {

    public SurveyExecutionException(String message) {
        super(message);
    }

    public SurveyExecutionException(String message, Throwable cause) {
        super(message, cause);
    }
}
