package org.grakovne.lissen.channel.audiobookshelf.common.model.user

import androidx.annotation.Keep
import com.squareup.moshi.FromJson
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.ToJson

@Keep
class PersonalizedFeedSeriesAdapter {
  @FromJson
  fun fromJson(reader: JsonReader): PersonalizedFeedSeriesResponse? =
    when (reader.peek()) {
      JsonReader.Token.NULL -> {
        reader.nextNull<Unit>()
        null
      }

      JsonReader.Token.BEGIN_OBJECT -> {
        readSeriesObject(reader)
      }

      JsonReader.Token.BEGIN_ARRAY -> {
        reader.beginArray()
        var first: PersonalizedFeedSeriesResponse? = null
        while (reader.hasNext()) {
          if (first == null) {
            first = readEntry(reader)
          } else {
            reader.skipValue()
          }
        }
        reader.endArray()
        first
      }

      JsonReader.Token.STRING -> {
        PersonalizedFeedSeriesResponse(name = reader.nextString())
      }

      else -> {
        reader.skipValue()
        null
      }
    }

  @ToJson
  fun toJson(
    writer: JsonWriter,
    value: PersonalizedFeedSeriesResponse?,
  ) {
    if (value == null) {
      writer.nullValue()
      return
    }
    writer.beginObject()
    writer.name("id").value(value.id)
    writer.name("name").value(value.name)
    writer.name("sequence").value(value.sequence)
    writer.endObject()
  }

  private fun readEntry(reader: JsonReader): PersonalizedFeedSeriesResponse? =
    when (reader.peek()) {
      JsonReader.Token.NULL -> {
        reader.nextNull<Unit>()
        null
      }

      JsonReader.Token.BEGIN_OBJECT -> {
        readSeriesObject(reader)
      }

      JsonReader.Token.STRING -> {
        PersonalizedFeedSeriesResponse(name = reader.nextString())
      }

      else -> {
        reader.skipValue()
        null
      }
    }

  private fun readSeriesObject(reader: JsonReader): PersonalizedFeedSeriesResponse {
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
    return PersonalizedFeedSeriesResponse(id = id, name = name, sequence = sequence)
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
