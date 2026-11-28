#ifndef TEKIT_LOG_H
#define TEKIT_LOG_H

/*
 * The static daemons normally run with stderr redirected to /dev/null by the launcher, so failures
 * before the control socket exists would be invisible. Every message also goes to logcat through
 * logd's /dev/socket/logdw so `adb logcat -s tekrootd` shows startup and helper failures.
 */
void tk_log(const char *format, ...) __attribute__((format(printf, 1, 2)));

#endif
