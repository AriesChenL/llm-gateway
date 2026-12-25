package com.lynn.gateway.protocol;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.protocol.ir.ContentPart;

/** 图片与文件在各协议写法之间的公共解析。 */
final class MediaParts {
    private static final String DEFAULT_FILE_TYPE = "application/pdf";

    private MediaParts() {}

    static ContentPart.ImagePart image(String url) {
        String[] data = parseDataUri(url);
        return data == null ? new ContentPart.ImagePart(null, null, url) : new ContentPart.ImagePart(data[0], data[1], null);
    }

    /** {@code fileData} 可以是 data URI，也可以是裸 base64；{@code fileUrl} 二选一。 */
    static ContentPart.FilePart file(String fileData, String fileUrl, String filename) {
        if (fileData == null || fileData.isEmpty()) {
            if (fileUrl == null || fileUrl.isEmpty()) {
                throw unsupported("files referenced by file_id");
            }
            return new ContentPart.FilePart(DEFAULT_FILE_TYPE, null, fileUrl, filename);
        }
        String[] data = parseDataUri(fileData);
        return data == null
                ? new ContentPart.FilePart(DEFAULT_FILE_TYPE, fileData, null, filename)
                : new ContentPart.FilePart(data[0], data[1], null, filename);
    }

    /** 目标上游放不下的内容明确报错，不能悄悄丢掉让模型凭空作答。 */
    static GatewayException unsupported(String what) {
        return GatewayException.badRequest(what + " cannot be sent to the upstream that serves this model");
    }

    private static String[] parseDataUri(String url) {
        if (!url.startsWith("data:")) return null;
        int semi = url.indexOf(";base64,");
        return semi <= 5 ? null : new String[]{url.substring(5, semi), url.substring(semi + 8)};
    }
}
