"""Read the listener preferences that SimpMusic already supports syncing."""

from google.protobuf import descriptor_pb2, descriptor_pool, message_factory


from schema import PORTABLE_KEYS


def preference_message():
    # Field numbers follow AndroidX DataStore's preferences.proto.
    schema = descriptor_pb2.FileDescriptorProto(name="preferences.proto", package="datastore")
    field_type = descriptor_pb2.FieldDescriptorProto
    string_set = schema.message_type.add(name="StringSet")
    string_set.field.add(name="strings", number=1, type=field_type.TYPE_STRING, label=field_type.LABEL_REPEATED)
    value = schema.message_type.add(name="Value")
    value.oneof_decl.add(name="value")
    for number, (name, kind) in enumerate((
        ("boolean", field_type.TYPE_BOOL),
        ("float", field_type.TYPE_FLOAT),
        ("integer", field_type.TYPE_INT32),
        ("long", field_type.TYPE_INT64),
        ("string", field_type.TYPE_STRING),
        ("string_set", field_type.TYPE_MESSAGE),
        ("double", field_type.TYPE_DOUBLE),
        ("bytes", field_type.TYPE_BYTES),
    ), start=1):
        field = value.field.add(name=name, number=number, type=kind, oneof_index=0)
        if name == "string_set":
            field.type_name = ".datastore.StringSet"
    entry = schema.message_type.add(name="PreferenceEntry")
    entry.field.add(name="key", number=1, type=field_type.TYPE_STRING)
    entry.field.add(name="value", number=2, type=field_type.TYPE_MESSAGE, type_name=".datastore.Value")
    preferences = schema.message_type.add(name="Preferences")
    preferences.field.add(
        name="preferences", number=1, type=field_type.TYPE_MESSAGE,
        type_name=".datastore.PreferenceEntry", label=field_type.LABEL_REPEATED,
    )
    pool = descriptor_pool.DescriptorPool()
    pool.Add(schema)
    return message_factory.GetMessageClass(pool.FindMessageTypeByName("datastore.Preferences"))


def portable_settings(content):
    profile = preference_message().FromString(content)
    settings = {}
    for entry in profile.preferences:
        if entry.key not in PORTABLE_KEYS:
            continue
        kind = entry.value.WhichOneof("value")
        if kind is None or kind == "bytes":
            continue
        value = getattr(entry.value, kind)
        if kind == "string_set":
            value = sorted(set(value.strings))
        settings[entry.key] = {"type": kind, "value": value}
    return settings
