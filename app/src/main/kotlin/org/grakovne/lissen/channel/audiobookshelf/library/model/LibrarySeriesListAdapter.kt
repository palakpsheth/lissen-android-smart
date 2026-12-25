package org.grakovne.lissen.channel.audiobookshelf.library.model

import androidx.annotation.Keep
import com.squareup.moshi.FromJson
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.ToJson

@Keep
class LibrarySeriesListAdapter {
  @FromJson
  fun fromJson(reader: JsonReader): List<LibrarySeriesResponse>? =
    when (reader.peek()) {
      JsonReader.Token.NULL -> {
        reader.nextNull<Unit>()
        null
      }

      JsonReader.Token.BEGIN_ARRAY -> {
        val entries = mutableListOf<LibrarySeriesResponse>()
        reader.beginArray()
        while (reader.hasNext()) {
          readEntry(reader)?.let(entries::add)
        }
        reader.endArray()
        entries
      }

      JsonReader.Token.BEGIN_OBJECT -> {
        listOfNotNull(readSeriesObject(reader))
      }

      JsonReader.Token.STRING -> {
        val name = reader.nextString().trim()
        if (name.isEmpty()) emptyList() else listOf(LibrarySeriesResponse(id = "", name = name, sequence = null))
      }

      else -> {
        reader.skipValue()
        null
      }
    }

  @ToJson
  fun toJson(
    writer: JsonWriter,
    value: List<LibrarySeriesResponse>?,
  ) {
    if (value == null) {
      writer.nullValue()
      return
    }
    writer.beginArray()
    for (entry in value) {
      writer.beginObject()
      writer.name("id").value(entry.id)
      writer.name("name").value(entry.name)
      writer.name("sequence").value(entry.sequence)
      writer.endObject()
    }
    writer.endArray()
  }

  private fun readEntry(reader: JsonReader): LibrarySeriesResponse? =
    when (reader.peek()) {
      JsonReader.Token.NULL -> {
        reader.nextNull<Unit>()
        null
      }

      JsonReader.Token.BEGIN_OBJECT -> {
        readSeriesObject(reader)
      }

      JsonReader.Token.STRING -> {
        val name = reader.nextString().trim()
        if (name.isEmpty()) null else LibrarySeriesResponse(id = "", name = name, sequence = null)
      }

      else -> {
        reader.skipValue()
        null
      }
    }

  private fun readSeriesObject(reader: JsonReader): LibrarySeriesResponse? {
    var id: String? = null
    var name: String? = null
    var sequence: String? = null
    reader.beginObject()
    while (reader.hasNext()) {
      when (reader.nextName()) {
        "id" -> id = readNullableString(reader)
        "name" -> name = readNullableString(reader)
        "sequence" -> sequence = readNullableString(reader)
        else -> reader.skipValue()
      }
    }
    reader.endObject()
    val resolvedName = name?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return LibrarySeriesResponse(
      id = id?.trim().orEmpty(),
      name = resolvedName,
      sequence = sequence,
    )
  }

  private fun readNullableString(reader: JsonReader): String? =
    when (reader.peek()) {
      JsonReader.Token.NULL -> {
        reader.nextNull<Unit>()
        null
      }

      JsonReader.Token.STRING, JsonReader.Token.NUMBER -> {
        reader.nextString()
      }

      else -> {
        reader.skipValue()
        null
      }
    }
}
