package com.example.sideworks.approval.handler;

import com.example.sideworks.approval.entity.Approval;
import com.example.sideworks.approval.entity.DocumentBehaviorType;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 등록된 {@link ApprovalDocumentHandler}를 문서 종류로 찾는다. 일반 문서는 처리기가 없다. */
@Component
public class ApprovalDocumentHandlers {

    private final Map<DocumentBehaviorType, ApprovalDocumentHandler> byType = new EnumMap<>(DocumentBehaviorType.class);

    public ApprovalDocumentHandlers(List<ApprovalDocumentHandler> handlers) {
        for (ApprovalDocumentHandler handler : handlers) {
            DocumentBehaviorType type = handler.behaviorType();
            if (type == DocumentBehaviorType.GENERAL) {
                throw new IllegalStateException("일반 문서에는 처리기를 등록하지 않습니다: " + handler.getClass().getName());
            }
            ApprovalDocumentHandler previous = byType.putIfAbsent(type, handler);
            if (previous != null) {
                throw new IllegalStateException("문서 종류 " + type + "의 처리기가 둘 이상입니다: "
                        + previous.getClass().getName() + ", " + handler.getClass().getName());
            }
        }
    }

    /** 문서 행의 업무 분류({@code document_type})로 처리기를 고른다. 잠금 뒤 추가 조회 없이 판단하기 위해서다. */
    public Optional<ApprovalDocumentHandler> find(Approval approval) {
        return approval.rowBehaviorType().map(byType::get);
    }
}
