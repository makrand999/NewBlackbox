package top.niunaijun.blackbox.core.system.notification;

import android.app.NotificationChannel;
import android.app.NotificationChannelGroup;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;


public class NotificationRecord {
    public static final int MAX_RECORDED = 50;

    public static final class RecordedNotification {
        public final long sequence;
        public final int id;
        public final String tag;
        public final String channelId;
        public final long timestampMs;
        public final String title;
        public final String text;
        public final String bigText;
        public final String subText;
        public final List<String> actions;
        public boolean active;

        public RecordedNotification(long sequence, int id, String tag, String channelId, long timestampMs,
                                    String title, String text, String bigText, String subText,
                                    List<String> actions, boolean active) {
            this.sequence = sequence;
            this.id = id;
            this.tag = tag;
            this.channelId = channelId;
            this.timestampMs = timestampMs;
            this.title = title;
            this.text = text;
            this.bigText = bigText;
            this.subText = subText;
            this.actions = actions == null ? new ArrayList<>() : actions;
            this.active = active;
        }
    }

    public final Map<String, NotificationChannel> mNotificationChannels = new HashMap<>();
    public final Map<String, NotificationChannelGroup> mNotificationChannelGroups = new HashMap<>();
    public final Set<Integer> mIds = new HashSet<>();
    public final ArrayDeque<RecordedNotification> mHistory = new ArrayDeque<>();
    public long mNextSequence = 0;
}
