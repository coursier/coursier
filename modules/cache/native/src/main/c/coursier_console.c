// Console-related helpers, for progress bars

#ifndef _WIN32
// localtime_r and ioctl aren't part of standard C, that Scala Native compiles C files as
#define _DEFAULT_SOURCE
#ifdef __APPLE__
#define _DARWIN_C_SOURCE
#endif
#endif

#include <stddef.h>
#include <time.h>

#ifdef _WIN32

#define WIN32_LEAN_AND_MEAN
#include <windows.h>

#ifndef ENABLE_VIRTUAL_TERMINAL_PROCESSING
#define ENABLE_VIRTUAL_TERMINAL_PROCESSING 0x0004
#endif

// Returns 1, and sets width and height, if the process has a console, 0 else
int coursier_console_size(int *width, int *height) {
  CONSOLE_SCREEN_BUFFER_INFO info;
  DWORD handles[] = {STD_ERROR_HANDLE, STD_OUTPUT_HANDLE};
  for (int i = 0; i < 2; i++) {
    if (GetConsoleScreenBufferInfo(GetStdHandle(handles[i]), &info)) {
      *width = info.srWindow.Right - info.srWindow.Left + 1;
      *height = info.srWindow.Bottom - info.srWindow.Top + 1;
      return *width > 0 && *height > 0;
    }
  }
  return 0;
}

// Has the console interpret ANSI escape codes, returns 0 if it can't
int coursier_enable_ansi_output(void) {
  DWORD handles[] = {STD_ERROR_HANDLE, STD_OUTPUT_HANDLE};
  int enabled = 0;
  for (int i = 0; i < 2; i++) {
    HANDLE handle = GetStdHandle(handles[i]);
    DWORD mode;
    if (GetConsoleMode(handle, &mode) &&
        SetConsoleMode(handle, mode | ENABLE_VIRTUAL_TERMINAL_PROCESSING))
      enabled = 1;
  }
  return enabled;
}

static int to_local_time(time_t time, struct tm *res) { return localtime_s(res, &time) == 0; }

#else

#include <fcntl.h>
#include <sys/ioctl.h>
#include <unistd.h>

static int size_of(int fd, int *width, int *height) {
  struct winsize size;
  if (ioctl(fd, TIOCGWINSZ, &size) != 0 || size.ws_col == 0 || size.ws_row == 0)
    return 0;
  *width = size.ws_col;
  *height = size.ws_row;
  return 1;
}

// Returns 1, and sets width and height, if the process has a terminal, 0 else
int coursier_console_size(int *width, int *height) {
  if (size_of(STDERR_FILENO, width, height) || size_of(STDOUT_FILENO, width, height))
    return 1;
  int fd = open("/dev/tty", O_RDONLY | O_CLOEXEC);
  if (fd < 0)
    return 0;
  int res = size_of(fd, width, height);
  close(fd);
  return res;
}

int coursier_enable_ansi_output(void) { return 1; }

static int to_local_time(time_t time, struct tm *res) { return localtime_r(&time, res) != NULL; }

#endif

// Writes a time, in seconds since the Unix epoch, as yyyy-MM-dd HH:mm:ss in the local time zone.
// Returns the length of the result, 0 upon error.
int coursier_format_time(long long seconds, char *buffer, int length) {
  struct tm tm;
  if (!to_local_time((time_t)seconds, &tm))
    return 0;
  return (int)strftime(buffer, (size_t)length, "%Y-%m-%d %H:%M:%S", &tm);
}
