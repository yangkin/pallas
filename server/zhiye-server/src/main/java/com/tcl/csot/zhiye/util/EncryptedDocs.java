package com.tcl.csot.zhiye.util;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 识别公司文档加密系统（TSD / 天锐等）包过的文件。
 * 这类文件在磁盘上是 "%TSD-Header-###%" 开头的加密容器，服务端拿到的不是 zip/XML，无法解析出正文；
 * 平台不解密（也不应该尝试绕过），只做识别并给用户明确提示。
 */
public final class EncryptedDocs {
    private static final byte[] TSD_MAGIC = "%TSD-Header-###%".getBytes(StandardCharsets.US_ASCII);

    private EncryptedDocs() {}

    public static boolean isEncryptedContainer(byte[] data) {
        return data != null && data.length >= TSD_MAGIC.length
                && Arrays.equals(Arrays.copyOfRange(data, 0, TSD_MAGIC.length), TSD_MAGIC);
    }

    /** 给用户看的说明；用于对话/创造附件无法解析正文场景。 */
    public static String encryptedHint(String name) {
        return "文件「" + name + "」被公司文档加密系统（TSD）加密，服务端读不到里面的文字。"
                + "请先在加密客户端里解密、另存一份未加密文件后重新上传，或把文字直接粘贴到对话里。";
    }

    /** 用于应用对象存储上传：不阻断原样归档下载，但明确提醒无法在线解析/预览正文。 */
    public static String storageEncryptedHint(String name) {
        return "文件「" + name + "」带有公司文档加密系统（TSD）加密头：已原样保存到对象存储，内网同事下载后可在本地正常打开；"
                + "若应用需要在线预览或解析正文，请先在加密客户端解密后再上传。";
    }
}
