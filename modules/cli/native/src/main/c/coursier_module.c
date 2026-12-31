#ifdef _WIN32

#define WIN32_LEAN_AND_MEAN
#include <windows.h>

// Writes the path of the current executable, as UTF-16, returns its length, or 0 upon error
int coursier_module_file_name(unsigned short *buffer, int length) {
  DWORD res = GetModuleFileNameW(NULL, (wchar_t *)buffer, (DWORD)length);
  // the path is truncated if it doesn't fit
  return res >= (DWORD)length ? 0 : (int)res;
}

#else

int coursier_module_file_name(unsigned short *buffer, int length) {
  (void)buffer;
  (void)length;
  return 0;
}

#endif
