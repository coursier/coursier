#ifdef COURSIER_GZIP

#include <stdlib.h>
#include <zlib.h>

// Decompresses gzip members, see GzipReader.scala

void *coursier_gzip_new(void) {
  // zeroed, so that zlib uses its default allocator
  z_stream *stream = calloc(1, sizeof(z_stream));
  // 16 is for the gzip format only: zlib reads headers, and checks CRCs and sizes
  if (stream != NULL && inflateInit2(stream, 16 + MAX_WBITS) != Z_OK) {
    free(stream);
    stream = NULL;
  }
  return stream;
}

void coursier_gzip_free(void *stream) {
  inflateEnd(stream);
  free(stream);
}

// To be called between members
void coursier_gzip_reset(void *stream) { inflateReset(stream); }

// Substracts what was read and written from the lengths
//
// Returns 0 if there may be more, 1 at the end of a member, and -1 upon error
int coursier_gzip_inflate(void *stream0, const char *input, int *input_length, char *output,
                          int *output_length) {
  z_stream *stream = stream0;
  stream->next_in = (Bytef *)input;
  stream->avail_in = *input_length;
  stream->next_out = (Bytef *)output;
  stream->avail_out = *output_length;
  int res = inflate(stream, Z_NO_FLUSH);
  *input_length = stream->avail_in;
  *output_length = stream->avail_out;
  if (res == Z_STREAM_END)
    return 1;
  // Z_BUF_ERROR only means that no progress could be made
  return res == Z_OK || res == Z_BUF_ERROR ? 0 : -1;
}

// Can be null
const char *coursier_gzip_error(void *stream) { return ((z_stream *)stream)->msg; }

#endif
