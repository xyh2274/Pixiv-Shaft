package ceui.lisa.download;

import android.content.Context;
import android.media.ExifInterface;
import android.net.Uri;
import android.text.TextUtils;

import java.util.List;

import ceui.lisa.activities.Shaft;
import ceui.lisa.core.DownloadItem;
import ceui.lisa.models.IllustsBean;
import ceui.lisa.models.TagsBean;
import ceui.lisa.utils.Common;

/**
 * 把作品的 tag 写入下载好的 JPEG 图片的 EXIF Keywords 字段。
 *
 * 选用的字段是 {@link ExifInterface#TAG_XP_KEYWORDS}（即 EXIF IFD0 中的 XPKeywords，
 * Windows 资源管理器「属性 → 详细信息 → 标记」、macOS Finder「简介 → 关键词」、
 * digiKam / XnView 等主流图片管理软件的「标签 / Keywords」字段都会读取它）。
 *
 * 限制：
 *   - 仅对 JPEG / JPG 生效：android.media.ExifInterface 对 PNG / WebP / GIF 的
 *     写入支持不完整，强行 saveAttributes 可能损坏图片，所以这里只处理 JPEG。
 *   - ugoira（动图）下载的是 zip，没有静态 JPEG，跳过。
 *   - 设置项 {@code Shaft.sSettings.isTagsToExif()} 关闭时不做任何事。
 *
 * 失败处理：所有异常被 catch 并写日志，绝不让 EXIF 写入失败影响已成功的下载。
 */
public final class ExifTagsWriter {

    private static final String TAG = "ExifTagsWriter";

    private ExifTagsWriter() {}

    /**
     * 在设置开启且为 JPEG 静态图时，把 tag 列表写入 [targetUri] 指向的图片的
     * EXIF XPKeywords 字段。必须在文件已完整写入之后调用（IO 线程）。
     */
    public static void writeTagsIfEnabled(Context context, Uri targetUri, DownloadItem downloadItem) {
        if (context == null || targetUri == null || downloadItem == null) {
            return;
        }
        if (!Shaft.sSettings.isTagsToExif()) {
            return;
        }
        IllustsBean illust = downloadItem.getIllust();
        if (illust == null || illust.isGif()) {
            return;
        }
        String name = downloadItem.getName();
        if (!isJpeg(name)) {
            Common.showLog(TAG + " skip non-jpeg file: " + name);
            return;
        }
        List<TagsBean> tags = illust.getTags();
        if (tags == null || tags.isEmpty()) {
            return;
        }
        String keywords = joinTagNames(tags);
        if (TextUtils.isEmpty(keywords)) {
            return;
        }
        try {
            ExifInterface exif = openExif(context, targetUri);
            if (exif == null) {
                Common.showLog(TAG + " openExif returned null for " + targetUri);
                return;
            }
            exif.setAttribute(ExifInterface.TAG_XP_KEYWORDS, keywords);
            exif.saveAttributes();
            Common.showLog(TAG + " wrote " + tags.size() + " tags to " + targetUri);
        } catch (Throwable t) {
            // 写 EXIF 失败属于「附加功能失败」，图片本身已经成功落盘，
            // 不能因为这里 throw 把整条下载链标 FAILED。
            Common.showLog(TAG + " failed: " + t);
        }
    }

    private static boolean isJpeg(String name) {
        if (TextUtils.isEmpty(name)) return false;
        String lower = name.toLowerCase();
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg");
    }

    private static String joinTagNames(List<TagsBean> tags) {
        // IPTC Keywords 惯例用 "; " 分隔；XPKeywords 是单字符串字段，
        // 主流软件（Windows / digiKam）也按 "; " 切分多关键词展示。
        StringBuilder sb = new StringBuilder();
        for (TagsBean t : tags) {
            if (t == null || TextUtils.isEmpty(t.getName())) continue;
            if (sb.length() > 0) sb.append("; ");
            sb.append(t.getName());
        }
        return sb.toString();
    }

    private static ExifInterface openExif(Context context, Uri targetUri) throws Exception {
        // file:// 直接走文件路径，最稳；content://（MediaStore / SAF）走
        // ContentResolver 构造，saveAttributes 会写回原 Uri。
        if ("file".equals(targetUri.getScheme())) {
            String path = targetUri.getPath();
            if (TextUtils.isEmpty(path)) return null;
            return new ExifInterface(path);
        }
        return new ExifInterface(context.getContentResolver(), targetUri);
    }
}
