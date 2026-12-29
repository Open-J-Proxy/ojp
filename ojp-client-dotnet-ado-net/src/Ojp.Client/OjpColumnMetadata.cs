namespace Ojp.Client;

public sealed record OjpColumnMetadata(
    string? Name,
    string? Label,
    int? JdbcType,
    string? TypeName,
    int? Precision,
    int? Scale,
    int? DisplaySize,
    int? Nullable,
    bool? ReadOnly);
