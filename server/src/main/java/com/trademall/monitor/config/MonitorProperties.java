package com.trademall.monitor.config;

import com.trademall.monitor.alert.AlertRule;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/** {@code trademall.monitor.*} 配置绑定。规则列表为空时告警引擎不做任何判定。 */
@ConfigurationProperties("trademall.monitor")
public class MonitorProperties {

    /** 总开关：false 时告警引擎不注册规则、不做任何 tick 工作。 */
    private boolean enabled = true;

    private Alert alert = new Alert();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Alert getAlert() {
        return alert;
    }

    public void setAlert(Alert alert) {
        this.alert = alert;
    }

    public static class Alert {

        private long checkIntervalMillis = 30_000L;

        private Channels channels = new Channels();

        private List<AlertRule> rules = new ArrayList<>();

        public long getCheckIntervalMillis() {
            return checkIntervalMillis;
        }

        public void setCheckIntervalMillis(long checkIntervalMillis) {
            this.checkIntervalMillis = checkIntervalMillis;
        }

        public Channels getChannels() {
            return channels;
        }

        public void setChannels(Channels channels) {
            this.channels = channels;
        }

        public List<AlertRule> getRules() {
            if (rules == null) {
                rules = new ArrayList<>();
            }
            return rules;
        }

        public void setRules(List<AlertRule> rules) {
            this.rules = rules;
        }
    }

    public static class Channels {

        private WeCom wecom = new WeCom();

        public WeCom getWecom() {
            return wecom;
        }

        public void setWecom(WeCom wecom) {
            this.wecom = wecom;
        }
    }

    public static class WeCom {

        private boolean enabled = false;

        private String webhook = "";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getWebhook() {
            return webhook;
        }

        public void setWebhook(String webhook) {
            this.webhook = webhook;
        }

        /** 只有开关打开且 webhook 非空才真正发请求。 */
        public boolean isActive() {
            return enabled && webhook != null && !webhook.isBlank();
        }
    }
}
