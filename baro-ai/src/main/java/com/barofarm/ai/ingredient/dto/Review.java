package com.barofarm.ai.ingredient.dto;

/**
 * 두 이름을 같은 재료로 볼지 관리자가 내린 결정.
 *
 * @param revision 관리자가 확인한 근거의 버전. 현재 버전과 다르면 다시 검토해야 한다.
 * @param decision 두 이름을 같은 재료로 등록하려면 APPROVE, 등록을 거절하려면 REJECT
 */
public record Review(String revision, String decision) { }
