using System.Text.Json.Nodes;

namespace Opngw.Sdk.Tests;

/// <summary>Realtime (kind realtime, opngw ADR-0156 §4): calls below /v1/realtime/{name}/.</summary>
public class RealtimeTests
{
    [Fact]
    public async Task CallsBelowTheBinding()
    {
        var proxy = new FakeProxy();
        proxy.On("*", "/v1/realtime/rtc/", FakeAnswer.JsonText("""{"ok":true,"token":"tok"}"""));
        using var env = proxy.Env(FakeProxy.Bindings(("rtc", "realtime"), ("cache", "sqlite")));
        Assert.Throws<WrongKindException>(() => env.Realtime("cache"));
        var rtc = env.Realtime("rtc");
        await rtc.GenerateIceServersAsync(60);
        await rtc.NewSessionAsync();
        await rtc.NewTracksAsync("s1", new JsonObject { ["tracks"] = new JsonArray() });
        await rtc.RenegotiateAsync("s1", "answer", "v=0");
        await rtc.CloseTracksAsync("s1", []);
        await rtc.NewDataChannelsAsync("s1", []);
        await rtc.UpdateTracksAsync("s1", []);
        await rtc.GetSessionAsync("s1");
        await rtc.CreateMeetingAsync("Standup");
        await rtc.GetMeetingAsync("m1");
        var p = await rtc.AddParticipantAsync("m1", "Ada", "u1");
        Assert.Equal("tok", (string?)p["token"]);
        await rtc.RefreshParticipantTokenAsync("m1", "p1");
        Assert.Equal(
            [
                "POST /v1/realtime/rtc/turn/ice-servers",
                "POST /v1/realtime/rtc/sfu/sessions/new",
                "POST /v1/realtime/rtc/sfu/sessions/s1/tracks/new",
                "PUT /v1/realtime/rtc/sfu/sessions/s1/renegotiate",
                "PUT /v1/realtime/rtc/sfu/sessions/s1/tracks/close",
                "POST /v1/realtime/rtc/sfu/sessions/s1/datachannels/new",
                "PUT /v1/realtime/rtc/sfu/sessions/s1/tracks/update",
                "GET /v1/realtime/rtc/sfu/sessions/s1",
                "POST /v1/realtime/rtc/meetings",
                "GET /v1/realtime/rtc/meetings/m1",
                "POST /v1/realtime/rtc/meetings/m1/participants",
                "POST /v1/realtime/rtc/meetings/m1/participants/p1/token",
            ],
            proxy.Requests.Select(r => r.Method + " " + r.Path).ToList());
    }
}
