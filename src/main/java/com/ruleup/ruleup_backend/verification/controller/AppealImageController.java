package com.ruleup.ruleup_backend.verification.controller;

import com.ruleup.ruleup_backend.common.docs.ApiErrorCodes;
import com.ruleup.ruleup_backend.common.error.ErrorCode;
import com.ruleup.ruleup_backend.common.image.UploadRateLimiter;
import com.ruleup.ruleup_backend.common.response.ApiResponse;
import com.ruleup.ruleup_backend.verification.dto.AppealImageResponse;
import com.ruleup.ruleup_backend.verification.service.AppealImageService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.UUID;

/** 이의 증빙 사진 업로드. base = /api/v1/appeals. */
@Tag(name = "이의제기", description = "인증 이의 증빙 사진 업로드")
@SecurityRequirement(name = "bearerAuth")
@RestController
@RequestMapping("/api/v1/appeals")
@RequiredArgsConstructor
public class AppealImageController {

    private final AppealImageService appealImageService;
    private final UploadRateLimiter uploadRateLimiter;

    @Operation(summary = "인증 이의제기 이미지 업로드",
            description = """
                    이의에 첨부할 증빙 사진을 올리고 URL 을 받는다. 그 URL 을 이의 제출의 `imageUrl` 로 넘긴다.

                    **사진은 선택이고 진위 확인에 쓰지 않는다** — 올렸다고 인용 확률이 달라지지 않으며,
                    올리지 않아도 형식 요건만 맞으면 인용된다. 업로드 자체는 이의 접수가 아니다.
                    """)
    @ApiErrorCodes({ErrorCode.IMAGE_TOO_LARGE, ErrorCode.IMAGE_CORRUPTED, ErrorCode.LOGIN_REQUIRED, ErrorCode.TOO_MANY_REQUESTS})
    @PostMapping(value = "/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<AppealImageResponse> upload(
            @AuthenticationPrincipal String userId,
            // part 이름은 프로필·챌린지 이미지와 같은 image 다. 여기만 file 이었던 탓에 클라가
            // 규약대로 보낸 요청이 400 으로 떨어졌다 — 이름이 어긋나면 바인딩 단계에서 끝난다.
            @RequestPart("image") MultipartFile image) {
        // 프로필·챌린지 사진과 같은 사용자별 한도(분당 10회). 여기만 빠져 있어 이의 없이도 10MB 사진을
        // 끝없이 쌓을 수 있었다(#379). 고객 문의 사진도 이 경로로 올라오지만 한 건에 3장까지라 걸리지 않는다.
        uploadRateLimiter.check(userId);
        return ApiResponse.ok(new AppealImageResponse(appealImageService.upload(UUID.fromString(userId), image)));
    }
}
