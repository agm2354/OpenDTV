package ph.opendtv.server;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Locale;

public final class ScanSchedule {
    private ScanSchedule() {}

    public static boolean isDue(Calendar current, String frequency, String time, int weekday, int monthday,
                                String lastRunDate) {
        if (current == null || !validTime(time)
                || !("weekly".equals(frequency) || "monthly".equals(frequency))
                || weekday < Calendar.SUNDAY || weekday > Calendar.SATURDAY
                || monthday < 1 || monthday > 31) return false;

        int hour = Integer.parseInt(time.substring(0, 2));
        int minute = Integer.parseInt(time.substring(3, 5));
        int currentHour = current.get(Calendar.HOUR_OF_DAY);
        int currentMinute = current.get(Calendar.MINUTE);
        if (currentHour < hour || (currentHour == hour && currentMinute < minute)) return false;
        if ("weekly".equals(frequency) && current.get(Calendar.DAY_OF_WEEK) != weekday) return false;
        if ("monthly".equals(frequency)
                && current.get(Calendar.DAY_OF_MONTH)
                != Math.min(monthday, current.getActualMaximum(Calendar.DAY_OF_MONTH))) return false;
        return !dateKey(current).equals(lastRunDate);
    }

    public static String dateKey(Calendar date) {
        return new SimpleDateFormat("yyyyMMdd", Locale.US).format(date.getTime());
    }

    private static boolean validTime(String value) {
        if (value == null || !value.matches("[0-9]{2}:[0-9]{2}")) return false;
        int hour = Integer.parseInt(value.substring(0, 2));
        int minute = Integer.parseInt(value.substring(3, 5));
        return hour < 24 && minute < 60;
    }
}
