package client

import (
	"reflect"
	"testing"

	pb "github.com/open-j-proxy/ojp-client-go-database-sql/internal/gen/go/com/openjproxy/grpc"
)

func TestDecodeValueShouldReturnTypedValueTextAndBytes(t *testing.T) {
	text := &pb.ParameterValue{Value: &pb.ParameterValue_TypedValue{TypedValue: &pb.TypedValue{
		TypeName: "jsonb",
		Payload:  &pb.TypedValue_Text{Text: `{"a":1}`},
	}}}
	got, err := decodeValue(text)
	if err != nil || got != `{"a":1}` {
		t.Errorf("decodeValue(text) = (%v, %v), want JSON text", got, err)
	}

	data := &pb.ParameterValue{Value: &pb.ParameterValue_TypedValue{TypedValue: &pb.TypedValue{
		TypeName: "vector",
		Payload:  &pb.TypedValue_Data{Data: []byte{1, 2, 3}},
	}}}
	got, err = decodeValue(data)
	if err != nil || !reflect.DeepEqual(got, []byte{1, 2, 3}) {
		t.Errorf("decodeValue(data) = (%v, %v), want bytes", got, err)
	}
}
