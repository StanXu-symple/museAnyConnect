package com.muse.connect.controller;

import com.muse.connect.aidoc.AiApiGroup;
import com.muse.connect.aidoc.AiDocMeta;
import com.muse.connect.aidoc.AiEndpoint;
import com.muse.connect.aidoc.AiField;
import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.HttpConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.constant.XRelayConstants;
import com.muse.connect.model.ApiKeyScope;
import com.muse.connect.model.RelayResponse;
import com.muse.connect.security.ApiAccess;
import com.muse.connect.service.ConnectorException;
import com.muse.connect.service.XRelayService;
import com.muse.connect.service.XRelayService.MediaUploadInput;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping(RouteConstants.API_RELAY_X_BASE)
@AiApiGroup(AiDocMeta.GROUP_X_RELAY)
@ApiAccess(scope = ApiKeyScope.RELAY_X, profileIdParam = SecurityConstants.PATH_VAR_PROFILE_ID)
public class XRelayController {

    private final XRelayService xRelayService;

    public XRelayController(XRelayService xRelayService) {
        this.xRelayService = xRelayService;
    }

    public record GenericXRequest(
            @AiField(AiDocMeta.FIELD_X_METHOD) String method,
            @AiField(AiDocMeta.FIELD_X_PATH) String path,
            @AiField(AiDocMeta.FIELD_X_QUERY_PARAMS) Map<String, String> queryParams,
            @AiField(AiDocMeta.FIELD_X_BODY) Object body
    ) {
    }

    public record MediaUploadItem(
            @AiField(AiDocMeta.FIELD_X_MEDIA_BASE64) String dataBase64,
            @AiField(AiDocMeta.FIELD_X_MEDIA_TYPE) String mediaType,
            @AiField(AiDocMeta.FIELD_X_MEDIA_ALT_TEXT) String altText
    ) {
    }

    public record PostTweetRequest(
            @AiField(AiDocMeta.FIELD_X_TWEET_TEXT) String text,
            @AiField(AiDocMeta.FIELD_X_REPLY_TO_TWEET_ID) String replyToTweetId,
            @AiField(AiDocMeta.FIELD_X_MEDIA_IDS) List<String> mediaIds,
            @AiField(AiDocMeta.FIELD_X_MEDIA_ITEMS) List<MediaUploadItem> media
    ) {
    }

    @AiEndpoint(AiDocMeta.EP_X_GENERIC_REQUEST)
    @PostMapping(RouteConstants.X_REQUEST)
    public RelayResponse relayRequest(
            @PathVariable @AiField(AiDocMeta.FIELD_X_PROFILE_ID) String profileId,
            @RequestBody GenericXRequest request
    ) {
        return xRelayService.relay(profileId, request.method(), request.path(), request.queryParams(), request.body());
    }

    @AiEndpoint(AiDocMeta.EP_X_UPLOAD_MEDIA)
    @PostMapping(value = RouteConstants.X_MEDIA, consumes = MediaType.APPLICATION_JSON_VALUE)
    public RelayResponse uploadMediaJson(
            @PathVariable @AiField(AiDocMeta.FIELD_X_PROFILE_ID) String profileId,
            @RequestBody MediaUploadItem request
    ) {
        if (request == null) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_DATA_REQUIRED);
        }
        return xRelayService.uploadMediaBase64(profileId, request.dataBase64(), request.mediaType(), request.altText());
    }

    /** 支持标准 multipart/form-data 文件上传（表单字段：file + 可选 altText），复用同一 /media 路由 */
    @PostMapping(value = RouteConstants.X_MEDIA, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public RelayResponse uploadMediaMultipart(
            @PathVariable String profileId,
            @RequestParam(XRelayConstants.MULTIPART_PARAM_FILE) MultipartFile file,
            @RequestParam(value = XRelayConstants.MULTIPART_PARAM_ALT_TEXT, required = false) String altText
    ) {
        if (file == null || file.isEmpty()) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_DATA_REQUIRED);
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException ex) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_READ_FAILED);
        }
        // curl 等客户端未指定类型时可能默认发送 application/octet-stream，此时交由服务端文件头魔数自动探测
        String contentType = file.getContentType();
        String declaredMime = (StringUtils.hasText(contentType)
                && !HttpConstants.MIME_APPLICATION_OCTET_STREAM.equalsIgnoreCase(contentType.trim()))
                ? contentType
                : null;
        return xRelayService.uploadMedia(profileId, new MediaUploadInput(bytes, declaredMime, altText));
    }

    @AiEndpoint(AiDocMeta.EP_X_POST_TWEET)
    @PostMapping(RouteConstants.X_TWEET)
    public RelayResponse postTweet(
            @PathVariable @AiField(AiDocMeta.FIELD_X_PROFILE_ID) String profileId,
            @RequestBody PostTweetRequest request
    ) {
        List<MediaUploadInput> inlineInputs = null;
        if (request.media() != null && !request.media().isEmpty()) {
            inlineInputs = new ArrayList<>(request.media().size());
            for (MediaUploadItem item : request.media()) {
                if (item == null) {
                    throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.X_MEDIA_DATA_REQUIRED);
                }
                inlineInputs.add(xRelayService.parseBase64Media(item.dataBase64(), item.mediaType(), item.altText()));
            }
        }
        return xRelayService.postTweet(
                profileId,
                request.text(),
                request.replyToTweetId(),
                request.mediaIds(),
                inlineInputs
        );
    }

    @AiEndpoint(AiDocMeta.EP_X_SEARCH_RECENT)
    @GetMapping(RouteConstants.X_SEARCH)
    public RelayResponse search(
            @PathVariable @AiField(AiDocMeta.FIELD_X_PROFILE_ID) String profileId,
            @RequestParam @AiField(AiDocMeta.FIELD_X_SEARCH_QUERY) String query,
            @RequestParam(defaultValue = RouteConstants.DEFAULT_X_MAX_RESULTS) @AiField(AiDocMeta.FIELD_X_MAX_RESULTS) int maxResults
    ) {
        return xRelayService.searchRecent(profileId, query, maxResults);
    }

    @AiEndpoint(AiDocMeta.EP_X_USER_BY_USERNAME)
    @GetMapping(RouteConstants.X_USER_BY_USERNAME)
    public RelayResponse userByUsername(
            @PathVariable @AiField(AiDocMeta.FIELD_X_PROFILE_ID) String profileId,
            @PathVariable @AiField(AiDocMeta.FIELD_X_USERNAME) String username
    ) {
        return xRelayService.getUserByUsername(profileId, username);
    }
}
