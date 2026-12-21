package com.ebpm.memory.v2.service;

import com.ebpm.memory.v2.model.V2Dtos.SummaryRequestDto;
import com.ebpm.memory.v2.model.V2Dtos.SummaryResponseDto;

/**
 * 单向调用 Python POST /internal/v2/summaries 的摘要服务接口（便于测试替换与真实联调）。
 */
public interface SummaryClient {
    SummaryResponseDto summarize(SummaryRequestDto request);
}
